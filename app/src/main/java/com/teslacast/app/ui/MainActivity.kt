package com.teslacast.app.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.teslacast.app.R
import com.teslacast.app.cast.ScreenCaptureService
import com.teslacast.app.control.RemoteControlAccessibilityService
import com.teslacast.app.databinding.ActivityMainBinding
import com.teslacast.app.model.CastConfig
import com.teslacast.app.model.CastMode
import com.teslacast.app.model.CastStatus
import com.teslacast.app.server.WebServerService
import com.teslacast.app.shizuku.ShizukuManager
import com.teslacast.app.util.AppListUtil
import com.teslacast.app.util.CastPrefs
import com.teslacast.app.util.FileLog
import com.teslacast.app.util.NetworkUtil
import com.teslacast.app.vpn.LocalVpnService

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "TC-Main"
        const val ACTION_RESUME_CAST = "com.teslacast.app.RESUME_CAST"
    }

    private lateinit var binding: ActivityMainBinding
    private var castConfig = CastConfig()
    private var castStatus = CastStatus.IDLE
    private var selectedAppPackage: String? = null
    @Volatile private var currentTunnelUrl: String? = null
    private var pendingResultCode: Int = 0
    private var pendingResultData: Intent? = null
    private var useVpnMode: Boolean = false
    private var autoResumeRequested = false
    private var projectionRequestInFlight = false

    private fun isIpUrl(url: String): Boolean {
        val host = url.removePrefix("https://").removePrefix("http://").substringBefore(":").substringBefore("/")
        val parts = host.split(".")
        return parts.size == 4 && parts.all { it.toIntOrNull() != null }
    }

    private fun setCastUrlAndHint(url: String, isVpn: Boolean) {
        binding.tvCastUrl.text = url
        binding.tvStatusHint.text = when {
            isIpUrl(url) -> "热点直连模式，在车机/电脑浏览器输入上方HTTPS地址访问（自签名证书，请点击\"高级\"→\"继续访问\"）"
            isVpn -> "DNS已更新，车机/电脑连接手机热点后用浏览器访问上方HTTPS地址（Let's Encrypt安全证书，无警告）"
            else -> "隧道已就绪，在车机浏览器输入上方地址开始投屏（H.264低延迟）"
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        projectionRequestInFlight = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            Log.i(TAG, "MediaProjection permission granted")
            pendingResultCode = result.resultCode
            pendingResultData = result.data
            if (WebServerService.isRunning()) {
                val updateIntent = Intent(this, WebServerService::class.java).apply {
                    action = WebServerService.ACTION_UPDATE_PROJECTION
                    putExtra(WebServerService.EXTRA_RESULT_CODE, pendingResultCode)
                    putExtra(WebServerService.EXTRA_RESULT_DATA, pendingResultData)
                }
                ContextCompat.startForegroundService(this, updateIntent)
                updateStatus(CastStatus.CASTING)
            } else if (useVpnMode) {
                prepareVpnPermission()
            } else {
                startCastServices(pendingResultCode, pendingResultData!!)
            }
        } else {
            Log.w(TAG, "MediaProjection permission denied")
            if (!WebServerService.isRunning()) {
                updateStatus(CastStatus.IDLE)
            }
            Toast.makeText(this, "屏幕录制权限被拒绝", Toast.LENGTH_SHORT).show()
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            Log.i(TAG, "VPN permission granted")
            startVpnAndServer()
        } else {
            Log.w(TAG, "VPN permission denied")
            updateStatus(CastStatus.IDLE)
            Toast.makeText(this, "VPN权限被拒绝，无法使用DNS域名模式", Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val tunnelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.teslacast.app.TUNNEL_URL" -> {
                    val url = intent.getStringExtra("url") ?: return
                    currentTunnelUrl = url
                    runOnUiThread {
                        if (castStatus == CastStatus.CASTING || castStatus == CastStatus.PREPARING) {
                            setCastUrlAndHint(url, useVpnMode)
                        }
                    }
                }
                "com.teslacast.app.TUNNEL_ERROR" -> {
                    val err = intent.getStringExtra("error") ?: "隧道启动失败"
                    runOnUiThread {
                        if (castStatus == CastStatus.CASTING || castStatus == CastStatus.PREPARING) {
                            binding.tvStatusHint.text = "隧道错误：$err\n请检查手机网络后重新开始投屏"
                            Toast.makeText(this@MainActivity, "隧道错误: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                "com.teslacast.app.SERVER_ERROR" -> {
                    val err = intent.getStringExtra("error") ?: "服务器启动失败"
                    runOnUiThread {
                        updateStatus(CastStatus.ERROR)
                        Toast.makeText(this@MainActivity, "服务器错误: $err", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        initViews()
        checkPermissions()
        registerReceivers()
        checkRunningStatus()

        if (intent?.action == ACTION_RESUME_CAST) {
            autoResumeRequested = true
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == ACTION_RESUME_CAST) {
            autoResumeRequested = true
            handleAutoResume()
        }
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction("com.teslacast.app.TUNNEL_URL")
            addAction("com.teslacast.app.TUNNEL_ERROR")
            addAction("com.teslacast.app.SERVER_ERROR")
        }
        ContextCompat.registerReceiver(
            this, tunnelReceiver, filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        WebServerService.onTunnelUrlReady = { url ->
            currentTunnelUrl = url
            runOnUiThread {
                if (castStatus == CastStatus.CASTING) {
                    setCastUrlAndHint(url, useVpnMode)
                }
            }
        }

    }

    private fun initViews() {
        binding.toggleResolution.check(R.id.btnNative)
        binding.toggleMode.check(R.id.btnFullScreen)

        castConfig = castConfig.copy(enableVpn = true, enableRemoteControl = true)
        useVpnMode = true
        binding.switchVpn.isChecked = true
        binding.switchVpn.isEnabled = true
        binding.switchVpn.alpha = 1f
        binding.switchRemote.isChecked = true
        updateVpnSwitchLabel(true)

        binding.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnFullScreen -> {
                        castConfig = castConfig.copy(castMode = CastMode.FULL_SCREEN)
                        binding.tvSelectApp.visibility = android.view.View.GONE
                    }
                    R.id.btnSingleApp -> {
                        castConfig = castConfig.copy(castMode = CastMode.SINGLE_APP)
                        binding.tvSelectApp.visibility = android.view.View.VISIBLE
                    }
                }
            }
        }

        binding.toggleResolution.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                castConfig = when (checkedId) {
                    R.id.btn480p -> castConfig.copy(width = 854, height = 480, fps = 30, bitrate = 3_000_000)
                    R.id.btn720p -> castConfig.copy(width = 1280, height = 720, fps = 60, bitrate = 6_000_000)
                    R.id.btn1080p -> castConfig.copy(width = 1920, height = 1080, fps = 60, bitrate = 12_000_000)
                    R.id.btnNative -> castConfig.copy(width = 0, height = 0, fps = 0, bitrate = 0)
                    else -> castConfig
                }
            }
        }

        binding.switchVpn.setOnCheckedChangeListener { _, isChecked ->
            useVpnMode = isChecked
            castConfig = castConfig.copy(enableVpn = isChecked)
            updateVpnSwitchLabel(isChecked)
        }

        binding.switchRemote.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !isAccessibilityServiceEnabled()) {
                showAccessibilityDialog()
                binding.switchRemote.isChecked = false
            } else {
                castConfig = castConfig.copy(enableRemoteControl = isChecked)
            }
        }

        binding.tvSelectApp.setOnClickListener {
            showAppSelectDialog()
        }

        binding.btnStartCast.setOnClickListener {
            if (castStatus == CastStatus.CASTING || castStatus == CastStatus.PREPARING) {
                stopCast()
            } else {
                startCast()
            }
        }

        binding.btnCopyUrl.setOnClickListener {
            val url = binding.tvCastUrl.text.toString()
            if (url.isNotBlank() && url.startsWith("http")) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("cast_url", url))
                Toast.makeText(this, R.string.url_copied, Toast.LENGTH_SHORT).show()
            }
        }

        setupDimSettings()
    }

    private fun setupDimSettings() {
        val follow = CastPrefs.isDimFollowSystem(this)
        binding.switchDimFollowSystem.isChecked = follow
        binding.seekDimTimeout.max = ((CastPrefs.DIM_TIMEOUT_MAX_MS / 1000) - 1).toInt()
        val sec = (CastPrefs.getDimTimeoutMs(this) / 1000).toInt()
            .coerceIn(1, (CastPrefs.DIM_TIMEOUT_MAX_MS / 1000).toInt())
        binding.seekDimTimeout.progress = sec - 1
        applyDimFollowState(follow)

        binding.switchDimFollowSystem.setOnCheckedChangeListener { _, checked ->
            CastPrefs.setDimFollowSystem(this, checked)
            applyDimFollowState(checked)
        }

        binding.seekDimTimeout.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val ms = (progress + 1) * 1000L
                CastPrefs.setDimTimeoutMs(this@MainActivity, ms)
                binding.tvDimTimeout.text = formatDimTimeout(ms)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun applyDimFollowState(followSystem: Boolean) {
        binding.seekDimTimeout.isEnabled = !followSystem
        binding.tvDimTimeout.alpha = if (followSystem) 0.5f else 1f
        binding.tvDimTimeout.text = if (followSystem) {
            "跟随系统设置"
        } else {
            formatDimTimeout(CastPrefs.getDimTimeoutMs(this))
        }
    }

    private fun formatDimTimeout(ms: Long): String {
        val sec = ms / 1000
        return when {
            sec < 60 -> "$sec 秒"
            sec % 60 == 0L -> "${sec / 60} 分钟"
            else -> "${sec / 60} 分 ${sec % 60} 秒"
        }
    }

    private fun updateVpnSwitchLabel(vpnOn: Boolean) {
        binding.switchVpn.text = if (vpnOn) {
            "DNS域名模式（推荐 · HTTPS安全证书，车机/电脑连热点直接访问，无证书警告）"
        } else {
            "公网隧道模式（cloudflared，任意网络可用）"
        }
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun checkRunningStatus() {
        if (WebServerService.isRunning()) {
            updateStatus(CastStatus.CASTING)
            if (useVpnMode) {
                val savedUrl = currentTunnelUrl
                if (savedUrl != null) {
                    setCastUrlAndHint(savedUrl, true)
                } else {
                    val vpnUrl = NetworkUtil.getVpnHttpsUrl()
                    currentTunnelUrl = vpnUrl
                    setCastUrlAndHint(vpnUrl, true)
                }
            } else {
                binding.tvCastUrl.text = currentTunnelUrl ?: "等待隧道建立..."
            }
        }
    }

    private fun showAccessibilityDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_required)
            .setMessage("远程控制功能需要开启无障碍服务，才能将车机屏幕上的触摸操作转发到手机。\n\n请在无障碍设置中找到TeslaCast并开启。")
            .setPositiveButton(R.string.open_accessibility) { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAppSelectDialog() {
        val apps = AppListUtil.getInstalledApps(this)
        val dialogView = layoutInflater.inflate(R.layout.dialog_app_list, null)
        val recyclerView = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.recyclerView)
        val searchView = dialogView.findViewById<SearchView>(R.id.searchView)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.select_app)
            .setView(dialogView)
            .setNegativeButton(R.string.cancel, null)
            .create()

        val adapter = AppListAdapter(apps) { appInfo ->
            selectedAppPackage = appInfo.packageName
            castConfig = castConfig.copy(targetAppPackage = appInfo.packageName)
            binding.tvSelectApp.text = "已选择: ${appInfo.appName}"
            AppListUtil.launchApp(this, appInfo.packageName)
            dialog.dismiss()
        }

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?) = false
            override fun onQueryTextChange(newText: String?): Boolean {
                adapter.filter(newText ?: "")
                return true
            }
        })

        dialog.show()
    }

    private fun startCast() {
        if (castStatus == CastStatus.PREPARING) return
        updateStatus(CastStatus.PREPARING)

        if (castConfig.castMode == CastMode.SINGLE_APP && selectedAppPackage == null) {
            Toast.makeText(this, "请先选择要投屏的应用", Toast.LENGTH_SHORT).show()
            updateStatus(CastStatus.IDLE)
            return
        }

        if (castConfig.enableRemoteControl && !isAccessibilityServiceEnabled()) {
            showAccessibilityDialog()
            updateStatus(CastStatus.IDLE)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            showOverlayPermissionDialog()
            updateStatus(CastStatus.IDLE)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(this)) {
            showWriteSettingsDialog()
            updateStatus(CastStatus.IDLE)
            return
        }

        requestScreenCapture()
    }

    private fun showWriteSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle("需要修改系统设置权限")
            .setMessage("为在投屏闲置时自动降低屏幕亮度以省电，需要授予「修改系统设置」权限。\n\n授权后请重新点击开始投屏。")
            .setPositiveButton("去授权") { _, _ ->
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        android.net.Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this, "无法打开设置页面，请手动在设置中授予修改系统设置权限", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showOverlayPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle("需要悬浮窗权限")
            .setMessage("为保持投屏期间屏幕常亮，需要授予悬浮窗权限。\n\n授权后请重新点击开始投屏。")
            .setPositiveButton("去授权") { _, _ ->
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this, "无法打开设置页面，请手动在设置中授予悬浮窗权限", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun requestScreenCapture() {
        if (projectionRequestInFlight) return
        projectionRequestInFlight = true
        try {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val intent: Intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                buildProjectionIntentApi34(projectionManager)
            } else {
                if (castConfig.castMode == CastMode.SINGLE_APP) {
                    Toast.makeText(this, "单应用投屏需要 Android 14 及以上，本次将使用整屏投屏", Toast.LENGTH_LONG).show()
                }
                projectionManager.createScreenCaptureIntent()
            }
            mediaProjectionLauncher.launch(intent)
        } catch (e: Exception) {
            Log.e(TAG, "requestScreenCapture failed", e)
            projectionRequestInFlight = false
            Toast.makeText(this, "无法启动屏幕录制授权，请重试", Toast.LENGTH_SHORT).show()
            updateStatus(CastStatus.IDLE)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun buildProjectionIntentApi34(projectionManager: MediaProjectionManager): Intent {
        return try {
            val config = if (castConfig.castMode == CastMode.SINGLE_APP) {
                MediaProjectionConfig.createConfigForUserChoice()
            } else {
                MediaProjectionConfig.createConfigForDefaultDisplay()
            }
            val intent = projectionManager.createScreenCaptureIntent(config)
            Log.i(TAG, "requestScreenCapture: mode=${castConfig.castMode} app-share=${castConfig.castMode == CastMode.SINGLE_APP}")
            intent
        } catch (e: Throwable) {
            Log.w(TAG, "createScreenCaptureIntent(config) failed, fallback to default: ${e.message}")
            projectionManager.createScreenCaptureIntent()
        }
    }

    private fun prepareVpnPermission() {
        val vpnIntent = VpnService.prepare(this)
        if (vpnIntent != null) {
            try {
                vpnPermissionLauncher.launch(vpnIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch VPN permission intent", e)
                Toast.makeText(this, "无法启动VPN授权，请重试", Toast.LENGTH_SHORT).show()
                updateStatus(CastStatus.IDLE)
            }
        } else {
            startVpnAndServer()
        }
    }

    private fun startVpnAndServer() {
        val vpnIntent = Intent(this, LocalVpnService::class.java).apply {
            action = LocalVpnService.ACTION_CONNECT
        }
        ContextCompat.startForegroundService(this, vpnIntent)
        startCastServices(pendingResultCode, pendingResultData!!)
    }

    private fun startCastServices(resultCode: Int, resultData: Intent) {
        Log.i(TAG, "startCastServices H.264 mode vpn=$useVpnMode rc=${castConfig.enableRemoteControl} mode=${castConfig.castMode}")
        CastPrefs.setCastActive(this, true, useVpnMode, castConfig)
        val serverIntent = Intent(this, WebServerService::class.java).apply {
            action = WebServerService.ACTION_START
            putExtra(WebServerService.EXTRA_USE_VPN, useVpnMode)
            putExtra(WebServerService.EXTRA_CONFIG, castConfig)
            putExtra(WebServerService.EXTRA_RESULT_CODE, resultCode)
            putExtra(WebServerService.EXTRA_RESULT_DATA, resultData)
        }
        ContextCompat.startForegroundService(this, serverIntent)

        currentTunnelUrl = null
        updateStatus(CastStatus.CASTING)

        if (useVpnMode) {
            val localIp = NetworkUtil.getBestHotspotGatewayIp()
            val domainUrl = NetworkUtil.getDomainHttpsUrl()
            val hotspotOn = NetworkUtil.isHotspotActive(this)
            if (hotspotOn && localIp != NetworkUtil.HOTSPOT_DEFAULT_IP) {
                val localUrl = NetworkUtil.getLocalIpUrl()
                binding.tvCastUrl.text = localUrl
                binding.tvStatusHint.text = "热点模式已启动，在车机/电脑浏览器输入上方IP地址访问（自签名证书，请点击\"高级\"→\"继续访问\"）。域名：$domainUrl"
            } else {
                binding.tvCastUrl.text = domainUrl
                binding.tvStatusHint.text = if (hotspotOn) {
                    "DNS域名模式已启动，正在更新DNS...车机/电脑连接手机热点后用浏览器访问上方HTTPS地址"
                } else {
                    "⚠ 请先开启手机热点，让车机/电脑连接热点后再访问上方HTTPS地址（DNS会在热点开启后自动更新）"
                }
            }
        } else {
            binding.tvCastUrl.text = "局域网直连模式已启动"
            binding.tvStatusHint.text = "H.264编码中，车机/电脑连接同一网络后访问上方地址"
        }
    }

    private fun stopCast() {
        CastPrefs.clearCastActive(this)
        WebServerService.onTunnelUrlReady = null
        currentTunnelUrl = null

        startService(Intent(this, LocalVpnService::class.java).apply {
            action = LocalVpnService.ACTION_DISCONNECT
        })

        startService(Intent(this, WebServerService::class.java).apply {
            action = WebServerService.ACTION_STOP
        })
        updateStatus(CastStatus.IDLE)
        binding.cardUrl.visibility = android.view.View.GONE
    }

    private fun updateStatus(status: CastStatus) {
        castStatus = status
        when (status) {
            CastStatus.IDLE -> {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.tvStatus.text = getString(R.string.not_casting)
                binding.tvStatusHint.text = if (useVpnMode)
                    "开启手机热点让车机/电脑连接，点击开始投屏（DNS域名 · HTTPS安全连接，无证书警告）"
                else
                    "开启手机热点，车机连接热点后点击开始投屏，通过局域网直连传输画面"
                binding.btnStartCast.text = getString(R.string.start_cast)
                binding.btnStartCast.backgroundTintList = getColorStateList(R.color.tesla_red)
                binding.btnStartCast.isEnabled = true
                binding.cardUrl.visibility = android.view.View.GONE
            }
            CastStatus.PREPARING -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.tvStatus.text = getString(R.string.preparing)
                binding.tvStatusHint.text = "正在初始化H.264投屏服务..."
                binding.btnStartCast.text = getString(R.string.preparing)
                binding.btnStartCast.backgroundTintList = getColorStateList(R.color.warning)
                binding.btnStartCast.isEnabled = false
            }
            CastStatus.CASTING -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.tvStatus.text = getString(R.string.casting)
                binding.btnStartCast.text = getString(R.string.stop_cast)
                binding.btnStartCast.backgroundTintList = getColorStateList(R.color.error)
                binding.btnStartCast.isEnabled = true
                binding.cardUrl.visibility = android.view.View.VISIBLE
                if (useVpnMode) {
                    binding.tvStatusHint.text = "DNS域名模式运行中，车机/电脑连接手机热点后访问上方HTTPS地址（Let's Encrypt安全证书，无警告；H.264低延迟）"
                } else {
                    binding.tvStatusHint.text = "cloudflared隧道正在启动（需约10-30秒），请稍候..."
                }
            }
            CastStatus.ERROR -> {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                binding.tvStatus.text = "投屏错误"
                binding.tvStatusHint.text = "请检查网络和权限设置后重试"
                binding.btnStartCast.text = getString(R.string.start_cast)
                binding.btnStartCast.backgroundTintList = getColorStateList(R.color.tesla_red)
                binding.btnStartCast.isEnabled = true
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceId = "$packageName/com.teslacast.app.control.RemoteControlAccessibilityService"
        val enabledServices = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        val accessibilityEnabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        return accessibilityEnabled == 1 && enabledServices.split(':').any { it.equals(serviceId, ignoreCase = true) }
    }

    override fun onResume() {
        super.onResume()
        if (autoResumeRequested) {
            autoResumeRequested = false
            handleAutoResume()
        }
        if (binding.switchRemote.isChecked && !isAccessibilityServiceEnabled()) {
            binding.switchRemote.isChecked = false
            castConfig = castConfig.copy(enableRemoteControl = false)
        }
    }

    private fun handleAutoResume() {
        autoResumeRequested = false
        if (WebServerService.isRunning()) {
            FileLog.i(TAG, "handleAutoResume: requesting fresh MediaProjection permission")
            val savedCfg = CastPrefs.getConfig(this)
            useVpnMode = CastPrefs.getUseVpn(this)
            castConfig = savedCfg
            requestScreenCapture()
        } else {
            FileLog.i(TAG, "handleAutoResume: service not running, starting cast")
            startCast()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (_: Exception) {}
        try { unregisterReceiver(tunnelReceiver) } catch (_: Exception) {}
        WebServerService.onTunnelUrlReady = null
    }
}

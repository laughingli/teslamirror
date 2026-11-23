package com.teslacast.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.teslacast.app.cast.ScreenCaptureService
import com.teslacast.app.server.WebServerService
import com.teslacast.app.shizuku.ShizukuManager
import com.teslacast.app.util.DuckDnsUpdater
import com.teslacast.app.util.CastPrefs
import com.teslacast.app.util.FileLog
import com.teslacast.app.util.NetworkUtil
import com.teslacast.app.vpn.LocalVpnService

class TeslaCastApp : Application() {

    companion object {
        lateinit var instance: TeslaCastApp
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        FileLog.init(this)
        NetworkUtil.init(this)
        FileLog.i("App", "TeslaCastApp onCreate, sdk=${Build.VERSION.SDK_INT}")
        DuckDnsUpdater.init(this)
        createNotificationChannels()
        attemptAutoRecovery()
        ShizukuManager.init(this)
    }

    private fun attemptAutoRecovery() {
        if (CastPrefs.isCastActive(this) && !WebServerService.isRunning()) {
            FileLog.i("App", "Cast was active before process death, auto-starting in recovery mode")
            val savedCfg = CastPrefs.getConfig(this)
            val useVpn = CastPrefs.getUseVpn(this)

            if (useVpn) {
                try {
                    val vpnIntent = android.net.VpnService.prepare(this)
                    if (vpnIntent == null) {
                        FileLog.i("App", "VPN already authorized, starting LocalVpnService")
                        val vpnStartIntent = Intent(this, LocalVpnService::class.java).apply {
                            action = LocalVpnService.ACTION_CONNECT
                        }
                        ContextCompat.startForegroundService(this, vpnStartIntent)
                    } else {
                        FileLog.i("App", "VPN needs re-authorization, will request via MainActivity")
                    }
                } catch (e: Exception) {
                    FileLog.w("App", "VPN auto-start failed: ${e.message}")
                }
            }

            val intent = Intent(this, WebServerService::class.java).apply {
                action = WebServerService.ACTION_START
                putExtra(WebServerService.EXTRA_USE_VPN, useVpn)
                putExtra(WebServerService.EXTRA_CONFIG, savedCfg)
            }
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: Exception) {
                FileLog.e("App", "Failed to auto-start WebServerService: ${e.message}")
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channels = listOf(
                NotificationChannel(
                    ScreenCaptureService.CHANNEL_ID,
                    getString(R.string.notification_channel_cast),
                    NotificationManager.IMPORTANCE_LOW
                ),
                NotificationChannel(
                    WebServerService.CHANNEL_ID,
                    getString(R.string.notification_channel_server),
                    NotificationManager.IMPORTANCE_LOW
                ),
                NotificationChannel(
                    LocalVpnService.CHANNEL_ID,
                    getString(R.string.notification_channel_vpn),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            val manager = getSystemService(NotificationManager::class.java)
            channels.forEach { manager.createNotificationChannel(it) }
        }
    }
}

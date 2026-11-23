package com.teslacast.app.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku

object ShizukuManager {

    private const val TAG = "TC-Shizuku"
    const val REQUEST_CODE = 0x5A01

    @Volatile private var service: IShellUserService? = null
    @Volatile private var bound = false
    @Volatile private var appContext: Context? = null

    private val args: Shizuku.UserServiceArgs by lazy {
        val ctx = appContext ?: throw IllegalStateException("ShizukuManager not initialized")
        Shizuku.UserServiceArgs(ComponentName(ctx.packageName, ShellUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("shell")
            .debuggable(false)
            .version(1)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = try { IShellUserService.Stub.asInterface(binder) } catch (e: Throwable) { null }
            bound = service != null
            Log.i(TAG, "user service connected bound=$bound")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            Log.w(TAG, "user service disconnected")
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "permission result granted=$granted")
            if (granted) bind()
        }
    }

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (e: Throwable) {
            Log.w(TAG, "add permission listener failed: ${e.message}")
        }
    }

    fun isAvailable(): Boolean = try { Shizuku.pingBinder() } catch (_: Throwable) { false }

    fun hasPermission(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }

    fun isReady(): Boolean = isAvailable() && hasPermission() && bound

    fun requestPermission(): Boolean {
        if (!isAvailable()) return false
        if (hasPermission()) {
            bind()
            return true
        }
        return try {
            Shizuku.requestPermission(REQUEST_CODE)
            false
        } catch (e: Throwable) {
            Log.w(TAG, "requestPermission failed: ${e.message}")
            false
        }
    }

    fun bind() {
        if (!isAvailable() || !hasPermission()) return
        try {
            Shizuku.bindUserService(args, connection)
            Log.i(TAG, "bindUserService requested")
        } catch (e: Throwable) {
            Log.w(TAG, "bindUserService failed: ${e.message}")
        }
    }

    fun unbind() {
        try { Shizuku.unbindUserService(args, connection, true) } catch (_: Throwable) {}
        service = null
        bound = false
    }

    fun launchAppOnDisplay(displayId: Int, packageName: String): Boolean =
        try { service?.launchAppOnDisplay(displayId, packageName) ?: false } catch (_: Throwable) { false }

    fun injectTouch(displayId: Int, x: Float, y: Float, action: Int) {
        try { service?.injectTouch(displayId, x, y, action) } catch (_: Throwable) {}
    }

    fun injectKey(keyCode: Int) {
        try { service?.injectKey(keyCode) } catch (_: Throwable) {}
    }

    fun shell(cmd: String): String? =
        try { service?.execCommand(cmd) } catch (_: Throwable) { null }

    fun shellNoResult(cmd: String) {
        try { service?.execCommand(cmd) } catch (_: Throwable) {}
    }
}

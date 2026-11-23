package com.teslacast.app.shizuku

import android.content.Context
import android.util.Log

class ShellUserService(private val ctx: Context) : IShellUserService.Stub() {

    companion object {
        private const val TAG = "TC-Shell"
    }

    override fun launchAppOnDisplay(displayId: Int, packageName: String): Boolean {
        return try {
            val launch = ctx.packageManager.getLaunchIntentForPackage(packageName)
            val comp = launch?.component
            val cmd = if (comp != null) {
                "am start --display $displayId -n ${comp.flattenToShortString()} --activity-reorder-to-front"
            } else {
                "am start --display $displayId -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $packageName"
            }
            Log.i(TAG, "launchAppOnDisplay: $cmd")
            exec(cmd)
        } catch (e: Exception) {
            Log.w(TAG, "launchAppOnDisplay failed: ${e.message}")
            false
        }
    }

    override fun injectTouch(displayId: Int, x: Float, y: Float, action: Int) {
        val type = when (action) {
            0 -> "DOWN"
            1 -> "MOVE"
            else -> "UP"
        }
        exec("input -d $displayId motionevent $type $x $y")
    }

    override fun injectKey(keyCode: Int) {
        exec("input keyevent $keyCode")
    }

    override fun execCommand(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            val exit = p.exitValue()
            if (out.isNotBlank()) out.trim()
            else if (err.isNotBlank()) "ERR($exit): ${err.trim()}"
            else "OK($exit)"
        } catch (e: Exception) {
            "EXC: ${e.message}"
        }
    }

    override fun destroy() {
        Log.i(TAG, "destroy, exiting shell user service")
        System.exit(0)
    }

    private fun exec(cmd: String): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            p.waitFor()
            p.exitValue() == 0
        } catch (e: Exception) {
            Log.w(TAG, "exec failed: ${e.message}")
            false
        }
    }
}

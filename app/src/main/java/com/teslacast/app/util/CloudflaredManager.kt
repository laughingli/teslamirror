package com.teslacast.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

class CloudflaredManager(private val context: Context) {

    interface Callback {
        fun onUrlReady(url: String)
        fun onError(error: String)
        fun onLog(line: String)
    }

    companion object {
        private const val TAG = "TC-Cloudflared"
        private const val BINARY_DIR_NAME = "cloudflared"
        private const val BINARY_NAME = "cloudflared"
        private const val BINARY_LIBNAME = "libcloudflared.so"
        private const val DOWNLOAD_URL = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64"
        private const val CONNECT_TIMEOUT = 15000
        private const val READ_TIMEOUT = 120000
        private const val STARTUP_TIMEOUT_MS = 90_000L
        private const val PROXY_PORT = 10086
        private val URL_PATTERN = Pattern.compile("https://[a-z0-9][a-z0-9\\-]+\\-[a-z0-9\\-]+\\.trycloudflare\\.com")
    }

    private var process: Process? = null
    private var readerThread: Thread? = null
    private var isRunning = AtomicBoolean(false)
    private var urlFound = AtomicBoolean(false)
    private var localProxy: LocalHttpProxy? = null

    fun startTunnel(localPort: Int, callback: Callback) {
        if (isRunning.get()) {
            FileLog.w(TAG, "Tunnel already running")
            return
        }
        isRunning.set(true)
        urlFound.set(false)

        Thread({
            try {
                val binary = resolveBinary(callback)
                if (binary == null) {
                    isRunning.set(false)
                    return@Thread
                }

                FileLog.i(TAG, "Starting cloudflared tunnel to localhost:$localPort, binary=${binary.absolutePath} canExec=${binary.canExecute()} exists=${binary.exists()}")
                callback.onLog("启动 cloudflared 隧道...")

                try {
                    localProxy?.stop()
                    localProxy = LocalHttpProxy(PROXY_PORT)
                    localProxy?.start()
                    FileLog.i(TAG, "Local DNS-resolving proxy started on 127.0.0.1:$PROXY_PORT")
                } catch (e: Exception) {
                    FileLog.w(TAG, "Failed to start local proxy: ${e.message}")
                    localProxy = null
                }

                var lastExit: LaunchResult? = null
                val maxAttempts = 3
                for (attempt in 1..maxAttempts) {
                    if (!isRunning.get()) break
                    if (urlFound.get()) break
                    if (attempt > 1) {
                        FileLog.i(TAG, "Retry attempt $attempt/$maxAttempts after 3s delay")
                        callback.onLog("重试中 ($attempt/$maxAttempts)...")
                        Thread.sleep(3000)
                    }
                    val exit = launchAndMonitor(binary, localPort, callback)
                    lastExit = exit
                    if (urlFound.get()) break
                    if (exit?.permDenied == true) break
                    FileLog.w(TAG, "cloudflared attempt $attempt exited with code ${exit?.code}")
                }
                isRunning.set(false)

                if (lastExit?.permDenied == true && !urlFound.get()) {
                    FileLog.e(TAG, "Permission denied executing cloudflared. Binary path=${binary.absolutePath} canExec=${binary.canExecute()}")
                    callback.onError("无法启动cloudflared：系统阻止了可执行文件运行。请尝试重启应用或重新安装。")
                }
            } catch (e: Exception) {
                FileLog.e(TAG, "Failed to start cloudflared", e)
                isRunning.set(false)
                callback.onError("启动隧道失败: ${e.message}")
            }
        }, "cloudflared-starter").apply {
            isDaemon = true
            start()
        }
    }

    private data class LaunchResult(val code: Int, val permDenied: Boolean, val lastOut: String)

    private fun launchAndMonitor(binary: File, localPort: Int, callback: Callback): LaunchResult? {
        val cmd = mutableListOf(
            binary.absolutePath,
            "--no-autoupdate",
            "--edge-ip-version", "4",
            "--no-tls-verify",
            "--protocol", "http2",
            "--retries", "10",
            "tunnel",
            "--url", "http://127.0.0.1:$localPort"
        )
        FileLog.i(TAG, "Launching: ${cmd.joinToString(" ")}")
        val pb = ProcessBuilder(cmd)
        pb.redirectErrorStream(true)
        pb.directory(context.filesDir)
        val env = pb.environment()
        env["GODEBUG"] = "netdns=cgo+2"
        val proxyUrl = "http://127.0.0.1:$PROXY_PORT"
        env["https_proxy"] = proxyUrl
        env["HTTPS_PROXY"] = proxyUrl
        env["http_proxy"] = proxyUrl
        env["HTTP_PROXY"] = proxyUrl
        env["no_proxy"] = "127.0.0.1,localhost"
        env["NO_PROXY"] = "127.0.0.1,localhost"
        FileLog.i(TAG, "Set GODEBUG=netdns=cgo+2 (fallback) and HTTPS_PROXY=$proxyUrl (DNS fix)")
        val androidCaDirs = listOf(
            "/apex/com.android.conscrypt/cacerts",
            "/system/etc/security/cacerts"
        )
        for (caDir in androidCaDirs) {
            val f = File(caDir)
            if (f.exists() && f.isDirectory) {
                val existing = env["SSL_CERT_DIR"]
                env["SSL_CERT_DIR"] = if (existing.isNullOrEmpty()) caDir else "$existing:$caDir"
                FileLog.i(TAG, "Set SSL_CERT_DIR to include $caDir")
                break
            }
        }
        env["SSL_CERT_FILE"]?.let {}
        FileLog.i(TAG, "SSL_CERT_DIR=${env["SSL_CERT_DIR"]} SSL_CERT_FILE=${env["SSL_CERT_FILE"]}")
        val proc: Process = try {
            pb.start()
        } catch (e: Exception) {
            FileLog.e(TAG, "ProcessBuilder.start() failed for ${binary.absolutePath}", e)
            return LaunchResult(-1,
                permDenied = e.message?.contains("Permission denied", ignoreCase = true) == true ||
                        e.message?.contains("cannot execute", ignoreCase = true) == true ||
                        e.message?.contains("error=13", ignoreCase = true) == true,
                lastOut = e.message ?: "start failed")
        }
        process = proc

        val reader = BufferedReader(InputStreamReader(proc.inputStream))
        val startTime = System.currentTimeMillis()
        val output = StringBuilder()
        var permDenied = false
        var errorFired = false

        readerThread = Thread({
            try {
                var line: String?
                while (reader.readLine().also { line = it } != null && isRunning.get()) {
                    val l = line!!
                    output.appendLine(l)
                    if (output.length > 4000) output.delete(0, output.length - 2000)
                    FileLog.i(TAG, "cfd: $l")

                    if (l.contains("permission denied", ignoreCase = true) ||
                        l.contains("cannot execute", ignoreCase = true) ||
                        l.contains("Permission denied")) {
                        permDenied = true
                    }

                    if (!urlFound.get() && !errorFired) {
                        val m = URL_PATTERN.matcher(l)
                        if (m.find() && !l.contains("api.trycloudflare.com") && !l.contains("requesting", ignoreCase = true)) {
                            val url = m.group()
                            urlFound.set(true)
                            FileLog.i(TAG, "Tunnel URL ready: $url")
                            callback.onUrlReady(url)
                        } else if (l.contains("ERR ") || l.contains("ERR!") || l.contains("failed to request quick Tunnel") || l.contains("failed to connect to origin") || l.contains("error registering tunnel")) {
                            errorFired = true
                            val msg = when {
                                l.contains("certificate signed by unknown authority") -> "TLS证书验证失败，请检查网络或使用VPN"
                                l.contains("failed to request quick Tunnel") -> "隧道注册失败，请检查网络后重试"
                                l.contains("failed to connect to origin") -> "连接本地服务失败"
                                else -> "隧道启动失败: ${l.take(200)}"
                            }
                            FileLog.e(TAG, "Cloudflared error: $msg | $l")
                            callback.onError(msg)
                        }
                    }

                    if (System.currentTimeMillis() - startTime > STARTUP_TIMEOUT_MS && !urlFound.get() && !errorFired) {
                        errorFired = true
                        FileLog.w(TAG, "Tunnel startup timeout, last output: ${output.takeLast(500)}")
                        callback.onError("隧道启动超时，请检查网络后重试")
                        break
                    }
                }
            } catch (e: Exception) {
                FileLog.w(TAG, "cloudflared reader stopped: ${e.message}")
            }
        }, "cloudflared-reader")
        readerThread?.isDaemon = true
        readerThread?.start()

        val exitCode = try { proc.waitFor() } catch (_: InterruptedException) { -1 }
        FileLog.i(TAG, "cloudflared exited with code $exitCode, permDenied=$permDenied")
        val lastOut = output.toString()
        return LaunchResult(exitCode, permDenied, lastOut)
    }

    private fun resolveBinary(callback: Callback): File? {
        val nativeBundled = File(context.applicationInfo.nativeLibraryDir, BINARY_LIBNAME)
        if (nativeBundled.exists() && nativeBundled.length() > 10_000_000) {
            FileLog.i(TAG, "Using bundled native lib: ${nativeBundled.absolutePath} size=${nativeBundled.length()} canExec=${nativeBundled.canExecute()}")
            if (!nativeBundled.canExecute()) {
                try {
                    nativeBundled.setExecutable(true, false)
                    nativeBundled.setReadable(true, false)
                } catch (_: Exception) {}
            }
            return nativeBundled
        }
        FileLog.i(TAG, "Bundled native lib not found at ${nativeBundled.absolutePath} (exists=${nativeBundled.exists()}, len=${if(nativeBundled.exists())nativeBundled.length() else 0}), falling back to filesDir")

        val dir = File(context.filesDir, BINARY_DIR_NAME)
        val binFile = File(dir, BINARY_NAME)
        if (binFile.exists() && binFile.length() > 10_000_000) {
            chmodExec(binFile)
            FileLog.i(TAG, "Using existing binary in filesDir: ${binFile.absolutePath} size=${binFile.length()} canExec=${binFile.canExecute()}")
            return binFile
        }

        if (!dir.exists()) dir.mkdirs()

        callback.onLog("首次启动，正在下载 cloudflared 组件（约36MB）...")
        FileLog.i(TAG, "Downloading cloudflared from $DOWNLOAD_URL")

        return try {
            val tmpFile = File(dir, "$BINARY_NAME.tmp")
            if (tmpFile.exists()) tmpFile.delete()

            val url = URL(DOWNLOAD_URL)
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "TeslaCast-Android/1.0")
            conn.connect()

            val code = conn.responseCode
            if (code !in 200..299) {
                callback.onError("下载 cloudflared 失败 (HTTP $code)，请检查网络或使用VPN")
                return null
            }

            val total = conn.contentLength
            var downloaded = 0L
            conn.inputStream.use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(65536)
                    var n: Int
                    var lastPct = -1
                    while (input.read(buf).also { n = it } != -1) {
                        output.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = (downloaded * 100 / total).toInt()
                            if (pct != lastPct && pct % 10 == 0) {
                                callback.onLog("下载中 $pct% (${downloaded / 1024 / 1024}MB/${total / 1024 / 1024}MB)")
                                lastPct = pct
                            }
                        }
                    }
                }
            }

            if (downloaded < 20_000_000) {
                callback.onError("下载文件过小($downloaded bytes)，可能下载失败，请重试")
                tmpFile.delete()
                return null
            }

            tmpFile.setReadable(true, false)
            chmodExec(tmpFile)
            if (binFile.exists()) binFile.delete()
            val renamed = tmpFile.renameTo(binFile)
            if (!renamed) {
                tmpFile.copyTo(binFile, overwrite = true)
                tmpFile.delete()
            }
            chmodExec(binFile)

            FileLog.i(TAG, "cloudflared downloaded, size=${binFile.length()} canExec=${binFile.canExecute()}")
            callback.onLog("cloudflared 下载完成")

            FileLog.w(TAG, "NOTE: On Android 14+, downloaded binary may fail to exec due to W^X. Bundled native lib is preferred.")
            binFile
        } catch (e: Exception) {
            FileLog.e(TAG, "Failed to download cloudflared", e)
            callback.onError("下载 cloudflared 失败: ${e.message}。请检查网络连接后重试。")
            null
        }
    }

    private fun chmodExec(file: File) {
        try {
            file.setExecutable(true, false)
            file.setReadable(true, false)
        } catch (_: Exception) {}
        val cmds = arrayOf(
            arrayOf("/system/bin/chmod", "755", file.absolutePath),
            arrayOf("/system/xbin/chmod", "755", file.absolutePath),
            arrayOf("chmod", "755", file.absolutePath)
        )
        for (cmd in cmds) {
            try {
                val p = Runtime.getRuntime().exec(cmd)
                val rc = p.waitFor()
                FileLog.i(TAG, "chmod via ${cmd[0]} rc=$rc canExec=${file.canExecute()}")
                if (file.canExecute()) break
            } catch (_: Exception) {}
        }
    }

    fun stopTunnel() {
        isRunning.set(false)
        try {
            process?.destroy()
        } catch (_: Exception) {}
        try {
            process?.waitFor()
        } catch (_: Exception) {}
        process = null
        readerThread?.interrupt()
        readerThread = null
        try {
            localProxy?.stop()
        } catch (_: Exception) {}
        localProxy = null
    }

    fun isRunning(): Boolean = isRunning.get()

    private fun getSystemDnsServer(): String? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val activeNetwork = cm.activeNetwork ?: return null
            val linkProps: LinkProperties = cm.getLinkProperties(activeNetwork) ?: return null
            val dnses = linkProps.dnsServers
            FileLog.i(TAG, "System DNS servers: $dnses")
            dnses.firstOrNull { it is java.net.Inet4Address }?.hostAddress
                ?: dnses.firstOrNull()?.hostAddress
        } catch (e: Exception) {
            FileLog.w(TAG, "Failed to get system DNS: ${e.message}")
            null
        }
    }
}

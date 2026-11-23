package com.teslacast.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.util.Log
import com.teslacast.app.vpn.LocalVpnService
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

object DuckDnsUpdater {

    private const val TAG = "DuckDnsUpdater"
    private var appContext: Context? = null

    private val updateInProgress = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private val nextAllowedUpdateAt = AtomicLong(0L)
    private val lastSuccessfulIp = AtomicLong(0L)

    private val BACKOFF_MS = longArrayOf(0, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L, 900_000L)
    private const val MAX_BACKOFF_MS = 900_000L

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun start() {
        Log.i(TAG, "DuckDNS updater ready")
        consecutiveFailures.set(0)
        nextAllowedUpdateAt.set(0L)
    }

    fun stop() {
        Log.i(TAG, "DuckDNS updater stopped")
    }

    fun resetBackoff() {
        consecutiveFailures.set(0)
        nextAllowedUpdateAt.set(0L)
    }

    fun updateNow(ip: String? = null): Boolean {
        val targetIp = ip ?: NetworkUtil.VPN_VIRTUAL_IP
        val domains = NetworkUtil.DOMAIN
        val token = NetworkUtil.DUCKDNS_TOKEN

        if (!updateInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "Update already in progress, skipping")
            return false
        }

        try {
            val now = System.currentTimeMillis()
            val nextAllowed = nextAllowedUpdateAt.get()
            val failures = consecutiveFailures.get()
            if (nextAllowed > now && failures > 0) {
                val waitSec = (nextAllowed - now) / 1000
                Log.i(TAG, "Backing off for ${waitSec}s (consecutive failures=$failures)")
                return false
            }

            val vpnRunning = LocalVpnService.isRunning()
            Log.i(TAG, "updateNow: vpnRunning=$vpnRunning, targetIp=$targetIp, failures=$failures")

            if (isDnsAlreadyPointingTo(domains, targetIp)) {
                Log.i(TAG, "DNS already points to $targetIp, skipping outbound update")
                recordSuccess()
                return true
            }

            val strategies = listOf(
                Strategy("bind+https", "www.duckdns.org", 443, true, SocketMode.NETWORK_BOUND),
                Strategy("bind+http", "www.duckdns.org", 80, false, SocketMode.NETWORK_BOUND),
                Strategy("protect+https", "www.duckdns.org", 443, true, SocketMode.PROTECTED_PLAIN),
                Strategy("protect+http", "www.duckdns.org", 80, false, SocketMode.PROTECTED_PLAIN)
            )

            var lastError: String? = null
            for (s in strategies) {
                try {
                    Log.d(TAG, "Trying strategy=${s.name}")
                    val result = doRequest(s, domains, token, targetIp)
                    if (result == "OK" || result == "NOCHANGE") {
                        Log.i(TAG, "DuckDNS updated OK via ${s.name}: $domains -> $targetIp (resp=$result)")
                        recordSuccess()
                        return true
                    } else {
                        lastError = "${s.name} returned '$result'"
                    }
                } catch (e: Exception) {
                    lastError = "${s.name}: ${e.javaClass.simpleName}: ${e.message}"
                    Log.d(TAG, "  $lastError")
                }
            }

            try {
                Log.d(TAG, "Fallback: network.openConnection (HTTPS)")
                val network = findBestNonVpnNetwork()
                if (network != null) {
                    val url = URL("https://www.duckdns.org/update?domains=$domains&token=$token&ip=$targetIp")
                    val conn = network.openConnection(url) as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    val code = conn.responseCode
                    val body = conn.inputStream.bufferedReader().use { it.readText().trim() }
                    conn.disconnect()
                    if (code == 200 && (body == "OK" || body == "NOCHANGE")) {
                        Log.i(TAG, "DuckDNS updated OK via network.openConnection: $domains -> $targetIp (resp=$body)")
                        recordSuccess()
                        return true
                    } else {
                        lastError = "openConnection: code=$code body=$body"
                    }
                }
            } catch (e: Exception) {
                lastError = "openConnection: ${e.javaClass.simpleName}: ${e.message}"
                Log.d(TAG, "  $lastError")
            }

            recordFailure()
            val backoff = getBackoffMs()
            Log.w(TAG, "All strategies FAILED (failures=${consecutiveFailures.get()}), next retry in ${backoff / 1000}s. Last error: $lastError")
            return false
        } finally {
            updateInProgress.set(false)
        }
    }

    private fun recordSuccess() {
        consecutiveFailures.set(0)
        nextAllowedUpdateAt.set(0L)
        lastSuccessfulIp.set(System.currentTimeMillis())
    }

    private fun recordFailure() {
        val f = consecutiveFailures.incrementAndGet()
        val backoff = getBackoffMs()
        nextAllowedUpdateAt.set(System.currentTimeMillis() + backoff)
    }

    private fun getBackoffMs(): Long {
        val f = consecutiveFailures.get()
        return if (f < BACKOFF_MS.size) BACKOFF_MS[f] else MAX_BACKOFF_MS
    }

    private fun isDnsAlreadyPointingTo(domain: String, expectedIp: String): Boolean {
        return try {
            val addrs = InetAddress.getAllByName(domain)
            for (addr in addrs) {
                if (addr.hostAddress == expectedIp) {
                    return true
                }
            }
            Log.d(TAG, "DNS for $domain resolves to [${addrs.joinToString { it.hostAddress ?: "?" }}], expected $expectedIp")
            false
        } catch (e: Exception) {
            Log.d(TAG, "DNS pre-check failed: ${e.message}")
            false
        }
    }

    private enum class SocketMode { PROTECTED_PLAIN, NETWORK_BOUND }

    private data class Strategy(
        val name: String, val host: String, val port: Int, val ssl: Boolean, val mode: SocketMode
    )

    private fun doRequest(s: Strategy, domains: String, token: String, ip: String): String {
        val network = findBestNonVpnNetwork()
        val socket = when (s.mode) {
            SocketMode.PROTECTED_PLAIN -> {
                val sock = Socket()
                val protectOk = protectSocketFd(sock)
                Log.d(TAG, "  PROTECTED_PLAIN protect(fd)=$protectOk")
                sock
            }
            SocketMode.NETWORK_BOUND -> {
                if (network == null) throw Exception("No non-VPN network available")
                network.socketFactory.createSocket()
            }
        }

        try {
            socket.soTimeout = 8000
            socket.connect(InetSocketAddress(s.host, s.port), 8000)

            val outSocket = if (s.ssl) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val sslSocket = sslFactory.createSocket(socket, s.host, s.port, true) as javax.net.ssl.SSLSocket
                sslSocket.startHandshake()
                sslSocket
            } else {
                socket
            }

            val path = "/update?domains=$domains&token=$token&ip=$ip"
            val request = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: ${s.host}\r\n")
                append("User-Agent: TeslaCast/1.0\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }

            OutputStreamWriter(outSocket.getOutputStream(), "UTF-8").use {
                it.write(request)
                it.flush()
            }

            val reader = BufferedReader(InputStreamReader(outSocket.getInputStream(), "UTF-8"))
            var body = ""
            var inBody = false
            var statusLine = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (!inBody) {
                    if (statusLine.isEmpty()) statusLine = line
                    if (line.isEmpty()) inBody = true
                } else {
                    body = line.trim()
                    break
                }
            }
            Log.d(TAG, "  Response: status='$statusLine' body='$body'")
            try { outSocket.close() } catch (_: Exception) {}
            return body
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun protectSocketFd(socket: Socket): Boolean {
        return try {
            val inst = LocalVpnService.getInstance()
            if (inst != null) {
                val fd = ParcelFileDescriptor.fromSocket(socket).fd
                inst.protect(fd)
            } else {
                true
            }
        } catch (e: Exception) {
            Log.d(TAG, "protectSocketFd(fd) failed: ${e.message}, trying protect(Socket)")
            try {
                LocalVpnService.protectSocket(socket)
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun findBestNonVpnNetwork(): Network? {
        val context = appContext ?: return null
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val networks = cm.allNetworks
            var bestNetwork: Network? = null
            var bestScore = 0
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                val linkProps = cm.getLinkProperties(net)
                val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                val isNotRestricted = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                if (isVpn || !hasInternet || !isNotRestricted) continue
                var score = 0
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score = 100
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score = 90
                else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score = 50
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
                if (score > bestScore) {
                    bestScore = score
                    bestNetwork = net
                }
            }
            if (bestNetwork == null) {
                cm.activeNetwork?.let { activeNet ->
                    val caps = cm.getNetworkCapabilities(activeNet)
                    if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        bestNetwork = activeNet
                    }
                }
            }
            bestNetwork
        } catch (e: Exception) {
            Log.d(TAG, "findBestNonVpnNetwork error: ${e.message}")
            null
        }
    }
}

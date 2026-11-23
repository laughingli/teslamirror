package com.teslacast.app.util

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class LocalHttpProxy(private val port: Int) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (running.get()) return
        running.set(true)
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", port))
        }
        FileLog.i(TAG, "Local HTTP CONNECT proxy listening on 127.0.0.1:$port")

        acceptThread = Thread({
            try {
                while (running.get()) {
                    val client = try {
                        serverSocket!!.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread({ handleClient(client) }, "proxy-${client.port}").apply {
                        isDaemon = true
                        start()
                    }
                }
            } catch (e: Exception) {
                FileLog.w(TAG, "Proxy accept loop ended: ${e.message}")
            }
        }, "proxy-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        acceptThread?.interrupt()
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30000
            val reader = client.getInputStream().bufferedReader()
            val firstLine = reader.readLine() ?: return
            FileLog.i(TAG, "proxy req: $firstLine")

            val parts = firstLine.split(" ")
            if (parts.size < 3 || parts[0] != "CONNECT") {
                client.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                client.close()
                return
            }

            val target = parts[1]
            val hostPort = target.split(":")
            val host = hostPort[0]
            val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443

            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            FileLog.i(TAG, "proxy CONNECT to $host:$port")

            val resolved = try {
                java.net.InetAddress.getByName(host)
            } catch (e: Exception) {
                FileLog.e(TAG, "proxy DNS resolve failed for $host: ${e.message}")
                client.getOutputStream().write("HTTP/1.1 502 DNS Fail\r\n\r\n".toByteArray())
                client.close()
                return
            }

            FileLog.i(TAG, "proxy resolved $host -> ${resolved.hostAddress}")

            val remote = Socket()
            remote.connect(InetSocketAddress(resolved, port), 15000)
            remote.soTimeout = 60000

            client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())

            val cIn = client.getInputStream()
            val cOut = client.getOutputStream()
            val rIn = remote.getInputStream()
            val rOut = remote.getOutputStream()

            val t1 = relayAsync("c2r", cIn, rOut) {
                try { remote.shutdownOutput() } catch (_: Exception) {}
            }
            val t2 = relayAsync("r2c", rIn, cOut) {
                try { client.shutdownOutput() } catch (_: Exception) {}
            }

            t1.join()
            t2.join()

            try { remote.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
            FileLog.i(TAG, "proxy CONNECT $host:$port done")
        } catch (e: Exception) {
            FileLog.w(TAG, "proxy client error: ${e.message}")
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun relayAsync(name: String, src: InputStream, dst: OutputStream, onDone: () -> Unit): Thread {
        return Thread({
            try {
                val buf = ByteArray(16384)
                while (running.get()) {
                    val n = try { src.read(buf) } catch (_: Exception) { -1 }
                    if (n <= 0) break
                    dst.write(buf, 0, n)
                    dst.flush()
                }
            } catch (e: Exception) {
                FileLog.i(TAG, "proxy relay $name end: ${e.message}")
            } finally {
                onDone()
            }
        }, "proxy-relay-$name").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val TAG = "TC-Proxy"
    }
}

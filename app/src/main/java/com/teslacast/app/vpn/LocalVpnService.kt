package com.teslacast.app.vpn

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import com.teslacast.app.R
import com.teslacast.app.ui.MainActivity
import com.teslacast.app.util.FileLog
import java.io.FileDescriptor
import java.io.FileInputStream
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap

class LocalVpnService : VpnService() {

    companion object {
        private const val TAG = "TC-VPN"
        const val CHANNEL_ID = "vpn_channel"
        const val ACTION_CONNECT = "com.teslacast.app.VPN_CONNECT"
        const val ACTION_DISCONNECT = "com.teslacast.app.VPN_DISCONNECT"

        const val VPN_ADDRESS = "100.99.9.9"
        internal const val CARRIER_ADDRESS = "169.254.99.1"
        const val PREFIX_LENGTH = 32
        private const val VPN_MTU = 1500
        private const val NOTIFICATION_ID = 1003

        @Volatile private var instance: LocalVpnService? = null

        fun isRunning(): Boolean = instance?.running == true

        fun getInstance(): LocalVpnService? = instance

        fun protectSocket(socket: java.net.Socket): Boolean {
            return try {
                val inst = instance
                if (inst != null && inst.running) {
                    inst.protect(socket)
                } else {
                    true
                }
            } catch (e: Exception) {
                Log.w(TAG, "protect socket failed: ${e.message}")
                false
            }
        }

        fun protectServerSocket(ss: ServerSocket): Boolean {
            return try {
                val inst = instance
                if (inst != null && inst.running) {
                    val fd = extractFd(ss)
                    if (fd >= 0) {
                        inst.protect(fd)
                        FileLog.i(TAG, "ServerSocket protected via fd=$fd")
                        true
                    } else {
                        FileLog.w(TAG, "Could not extract fd from ServerSocket")
                        false
                    }
                } else {
                    true
                }
            } catch (e: Exception) {
                Log.w(TAG, "protect ServerSocket failed: ${e.message}")
                false
            }
        }

        private fun extractFd(ss: ServerSocket): Int {
            fun getFdInt(fd: FileDescriptor): Int {
                try {
                    val f = FileDescriptor::class.java.getDeclaredField("descriptor")
                    f.isAccessible = true
                    val v = f.getInt(fd)
                    if (v > 0) return v
                } catch (_: Exception) {}
                try {
                    val m = FileDescriptor::class.java.getDeclaredMethod("getInt$")
                    m.isAccessible = true
                    val v = m.invoke(fd) as Int
                    if (v > 0) return v
                } catch (_: Exception) {}
                return -1
            }
            try {
                val getImpl = ServerSocket::class.java.getDeclaredMethod("getImpl")
                getImpl.isAccessible = true
                val impl = getImpl.invoke(ss)
                if (impl != null) {
                    val fdField = impl.javaClass.superclass?.getDeclaredField("fd")
                        ?: impl.javaClass.getDeclaredField("fd")
                    fdField.isAccessible = true
                    val fdObj = fdField.get(impl) as? FileDescriptor
                    if (fdObj != null && fdObj.valid()) {
                        val v = getFdInt(fdObj)
                        if (v > 0) return v
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "direct impl fd extract failed: ${e.javaClass.simpleName}")
            }
            val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            fun findFdRecursive(obj: Any?, depth: Int): Int {
                if (obj == null || depth > 10) return -1
                if (obj is FileDescriptor && obj.valid()) {
                    return getFdInt(obj)
                }
                if (!visited.add(obj)) return -1
                var cls: Class<*>? = obj.javaClass
                while (cls != null && cls != Any::class.java) {
                    for (f in cls.declaredFields) {
                        if (f.type.isPrimitive) continue
                        try {
                            f.isAccessible = true
                            val v = f.get(obj) ?: continue
                            if (v is FileDescriptor) {
                                val fd = findFdRecursive(v, depth + 1)
                                if (fd > 0) return fd
                            } else if (!v.javaClass.isArray && !v.javaClass.isEnum &&
                                       (v.javaClass.name.startsWith("java.") || v.javaClass.name.startsWith("javax.net.") ||
                                        v.javaClass.name.startsWith("sun.nio.") || v.javaClass.name.startsWith("libcore.io.")) &&
                                       (v.javaClass.name.contains("Socket") || v.javaClass.name.contains("Channel") ||
                                        v.javaClass.name.contains("FileDescriptor") || v.javaClass.name.contains("Io"))) {
                                val fd = findFdRecursive(v, depth + 1)
                                if (fd > 0) return fd
                            }
                        } catch (_: Exception) {}
                    }
                    cls = cls.superclass
                }
                return -1
            }
            val result = findFdRecursive(ss, 0)
            if (result <= 0) {
                Log.w(TAG, "fd extraction failed, ServerSocket class: ${ss.javaClass.name}")
            }
            return result
        }
    }

    private var tunnel: ParcelFileDescriptor? = null
    private var carrierTunnel: ParcelFileDescriptor? = null
    @Volatile private var running = false
    private var tunReaderThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> connect()
            ACTION_DISCONNECT -> disconnect()
        }
        return START_REDELIVER_INTENT
    }

    private fun connect() {
        if (running) return
        running = true
        showNotification()
        FileLog.i(TAG, "Establishing VPN address: $VPN_ADDRESS/$PREFIX_LENGTH")
        Log.i(TAG, "Establishing VPN address: $VPN_ADDRESS/$PREFIX_LENGTH")

        try {
            tunnel = addressBuilder(VPN_ADDRESS).establish()
            if (tunnel == null) {
                FileLog.e(TAG, "VPN establish returned null for $VPN_ADDRESS")
                disconnect()
                return
            }

            if (Build.VERSION.SDK_INT >= 33) {
                FileLog.i(TAG, "Android 13+: establishing carrier tunnel $CARRIER_ADDRESS to bypass hotspot ingress filter")
                carrierTunnel = addressBuilder(CARRIER_ADDRESS).establish()
                if (carrierTunnel == null) {
                    FileLog.e(TAG, "Carrier tunnel establish failed, closing main tunnel")
                    closeTunnel()
                    disconnect()
                    return
                }
            }

            startTunReader()
            val valid = validateActiveAddress()
            FileLog.i(TAG, "VPN address active: $VPN_ADDRESS (carrier=${Build.VERSION.SDK_INT >= 33}, valid=$valid)")
            Log.i(TAG, "VPN address active: $VPN_ADDRESS (carrier=${Build.VERSION.SDK_INT >= 33}, valid=$valid)")
        } catch (e: Exception) {
            FileLog.e(TAG, "VPN establish failed: ${e.message}", e)
            Log.e(TAG, "VPN establish failed: ${e.message}", e)
            disconnect()
        }
    }

    private fun addressBuilder(address: String) = Builder()
        .setSession("TeslaCast")
        .addAddress(address, PREFIX_LENGTH)
        .addRoute(address, PREFIX_LENGTH)
        .addAllowedApplication(packageName)
        .allowFamily(OsConstants.AF_INET6)
        .allowBypass()
        .setMtu(VPN_MTU)

    private fun startTunReader() {
        stopTunReader()
        val fd = tunnel?.fileDescriptor ?: return
        val t = Thread({
            val buf = ByteArray(VPN_MTU)
            var totalRead: Long = 0
            var lastLog = System.currentTimeMillis()
            try {
                val fis = FileInputStream(fd)
                FileLog.i(TAG, "TUN reader started")
                while (running) {
                    try {
                        val n = fis.read(buf)
                        if (n <= 0) {
                            Thread.sleep(10)
                            continue
                        }
                        totalRead += n
                        val now = System.currentTimeMillis()
                        if (now - lastLog > 30000 && totalRead > 0) {
                            FileLog.i(TAG, "TUN reader: discarded $totalRead bytes of stray packets")
                            totalRead = 0
                            lastLog = now
                        }
                    } catch (e: Exception) {
                        if (running) {
                            FileLog.w(TAG, "TUN reader error: ${e.message}")
                            Thread.sleep(50)
                        } else {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                FileLog.w(TAG, "TUN reader init failed: ${e.message}")
            }
            FileLog.i(TAG, "TUN reader stopped")
        }, "TUN-Reader")
        t.isDaemon = true
        t.start()
        tunReaderThread = t
    }

    private fun stopTunReader() {
        val t = tunReaderThread
        tunReaderThread = null
        t?.let {
            try { it.interrupt() } catch (_: Exception) {}
            try { it.join(500) } catch (_: Exception) {}
        }
    }

    private fun validateActiveAddress(): Boolean {
        return try {
            val fdOpen = tunnel?.fileDescriptor?.valid() == true
            if (Build.VERSION.SDK_INT < 33) {
                fdOpen
            } else {
                val alias = NetworkInterface.getByInetAddress(InetAddress.getByName(VPN_ADDRESS))
                val carrier = NetworkInterface.getByInetAddress(InetAddress.getByName(CARRIER_ADDRESS))
                val carrierFdOpen = carrierTunnel?.fileDescriptor?.valid() == true
                val intact = fdOpen && carrierFdOpen &&
                    alias != null && carrier != null &&
                    alias.index > 0 && carrier.index > 0 && carrier.isUp &&
                    alias.index != carrier.index
                if (!intact) {
                    FileLog.w(TAG, "VPN validation: fdOpen=$fdOpen carrierFdOpen=$carrierFdOpen " +
                        "aliasIdx=${alias?.index} carrierIdx=${carrier?.index} " +
                        "aliasUp=${alias?.isUp} carrierUp=${carrier?.isUp}")
                }
                intact
            }
        } catch (e: Exception) {
            FileLog.w(TAG, "VPN validation failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun showNotification() {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.vpn_notification_text))
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(pi).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE)
        }
    }

    private fun closeTunnel() {
        stopTunReader()
        val old = tunnel
        val oldCarrier = carrierTunnel
        tunnel = null
        carrierTunnel = null
        for (descriptor in listOfNotNull(oldCarrier, old)) {
            try { descriptor.close() } catch (_: Exception) {}
        }
    }

    private fun disconnect() {
        FileLog.i(TAG, "VPN disconnecting")
        running = false
        closeTunnel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        FileLog.i(TAG, "VPN disconnected")
    }

    override fun onRevoke() { disconnect(); super.onRevoke() }
    override fun onDestroy() {
        disconnect()
        if (instance === this) instance = null
        super.onDestroy()
    }
}

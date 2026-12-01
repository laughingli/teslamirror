package com.teslacast.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.io.BufferedReader
import java.io.FileReader
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtil {

    private var appContextRef: WeakReference<Context>? = null

    fun init(context: Context) {
        appContextRef = WeakReference(context.applicationContext)
    }

    const val VPN_VIRTUAL_IP = "100.99.9.9"
    const val PUBLIC_HOSTNAME = "carplay.tesair.co"
    const val SERVER_PORT = 8080
    const val HTTPS_SERVER_PORT = 8443
    const val VPN_SERVER_PORT = 8443
    const val VPN_HTTP_PORT = 80
    const val PUBLIC_PORT = 80
    const val SCHEME = "http"
    const val HTTPS_SCHEME = "https"
    const val HOTSPOT_DEFAULT_IP = "192.168.43.1"
    const val DOMAIN = "laughinglee.duckdns.org"
    const val DUCKDNS_TOKEN = "ac105122-4600-460b-a633-15a58a970c5f"
    const val CAR_ACCESS_URL = "https://laughinglee.duckdns.org:8443/"

    fun getCarAccessUrl(): String {
        val portStr = if (SERVER_PORT == 80) "" else ":$SERVER_PORT"
        return "$SCHEME://$DOMAIN$portStr"
    }

    fun getLocalHttpsUrl(): String {
        return "$HTTPS_SCHEME://$DOMAIN:$HTTPS_SERVER_PORT"
    }

    fun getWifiHttpsUrl(): String {
        val ip = findWlanClientIp() ?: getHotspotIpAddressCompat()
        return "$HTTPS_SCHEME://$ip:$HTTPS_SERVER_PORT"
    }

    fun getLocalIpUrl(): String {
        return "$HTTPS_SCHEME://${getBestHotspotGatewayIp()}:$HTTPS_SERVER_PORT"
    }

    fun getHotspotHttpUrl(): String {
        val ip = getBestHotspotGatewayIp()
        return "$SCHEME://$ip:$SERVER_PORT"
    }

    fun getHotspotHttpsUrl(): String {
        val ip = getBestHotspotGatewayIp()
        return "$HTTPS_SCHEME://$ip:$HTTPS_SERVER_PORT"
    }

    fun getVpnHttpUrl(): String {
        return formatUrl(VPN_VIRTUAL_IP, SERVER_PORT)
    }

    fun getVpnHttpsUrl(): String {
        return formatHttpsUrl(VPN_VIRTUAL_IP, HTTPS_SERVER_PORT)
    }

    fun getVpnDomainHttpsUrl(): String {
        return formatHttpsUrl(DOMAIN, HTTPS_SERVER_PORT)
    }

    fun getCastUrl(useVpn: Boolean = false): String {
        return if (useVpn) getVpnHttpUrl() else getCarAccessUrl()
    }

    fun getLocalAccessUrl(useVpn: Boolean = false): String {
        return if (useVpn) getVpnHttpUrl()
               else formatUrl(getWifiOrHotspotIp(), SERVER_PORT)
    }

    private fun formatUrl(host: String, port: Int): String {
        val portStr = if (port == 80) "" else ":$port"
        return "$SCHEME://$host$portStr"
    }

    private fun formatHttpsUrl(host: String, port: Int): String {
        val portStr = if (port == 443) "" else ":$port"
        return "$HTTPS_SCHEME://$host$portStr"
    }

    fun getDomainOnly(): String = DOMAIN

    fun getBestHotspotGatewayIp(): String {
        val tethered = findTetheredInterfaceIp()
        if (tethered != null) return tethered
        val apIp = findActiveApInterfaceIp()
        if (apIp != null) return apIp
        val fixed = findFixedHotspotIp()
        if (fixed != null) return fixed
        return HOTSPOT_DEFAULT_IP
    }

    private fun findTetheredInterfaceIp(): String? {
        return try {
            val cm = appContextRef?.get()?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val method = cm.javaClass.getDeclaredMethod("getTetheredIfaces")
            method.isAccessible = true
            val ifaces = method.invoke(cm) as? Array<*> ?: return null
            for (iface in ifaces) {
                val name = iface?.toString() ?: continue
                try {
                    val nif = NetworkInterface.getByName(name) ?: continue
                    if (!nif.isUp) continue
                    for (addr in Collections.list(nif.inetAddresses)) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip != "0.0.0.0" && !ip.startsWith("100.") && !ip.startsWith("169.254.")) {
                                return ip
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findActiveApInterfaceIp(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val name = intf.name ?: continue
                if (name == "lo" || name.startsWith("tun") || name.startsWith("rmnet")
                    || name.startsWith("ppp") || name.startsWith("dummy")
                    || name.startsWith("sit") || name.startsWith("ip6tnl")
                    || name.startsWith("v4-") || name.startsWith("ccmni")
                    || name.startsWith("ifb") || name.startsWith("gre")
                    || name.startsWith("p2p") || name.startsWith("wifi-aware")) {
                    continue
                }
                if (!intf.isUp) continue
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val sAddr = addr.hostAddress ?: continue
                        if (sAddr == "0.0.0.0") continue
                        if (isLikelyHotspotGateway(sAddr, name)) {
                            return sAddr
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun findFixedHotspotIp(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val name = intf.name ?: continue
                if (name.startsWith("wlan") || name.startsWith("ap") || name == "swlan0" || name == "wlan_ap") {
                    val addrs = Collections.list(intf.inetAddresses)
                    for (addr in addrs) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val sAddr = addr.hostAddress ?: continue
                            if (isHotspotSubnet(sAddr)) return sAddr
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun isLikelyHotspotGateway(ip: String, ifaceName: String): Boolean {
        if (ip == "192.168.43.1") return true
        if (ip == "192.168.137.1") return true
        if (isIpOnTetheredInterface(ip)) return true
        if ((ifaceName.startsWith("ap") || ifaceName.contains("ap")) && isHotspotSubnet(ip)) return true
        val parts = ip.split(".")
        if (parts.size == 4) {
            val last = parts[3]
            if ((ip.startsWith("192.168.") || ip.startsWith("172.16.") || ip.startsWith("172.17.") ||
                 ip.startsWith("172.18.") || ip.startsWith("172.19.") ||
                 ip.startsWith("172.20.") || ip.startsWith("172.21.") || ip.startsWith("172.22.") ||
                 ip.startsWith("172.23.") || ip.startsWith("172.24.") || ip.startsWith("172.25.") ||
                 ip.startsWith("172.26.") || ip.startsWith("172.27.") || ip.startsWith("172.28.") ||
                 ip.startsWith("172.29.") || ip.startsWith("172.30.") || ip.startsWith("172.31."))
                && (last == "1" || last == "254")) {
                return true
            }
            if (ip.startsWith("10.") && !isKnownCarrierIp(ip) && (last == "1" || last == "254")) {
                return true
            }
        }
        return false
    }

    fun findWlanClientIp(): String? {
        val tetheredNames = getTetheredInterfaceNames()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val name = intf.name ?: continue
                if (!name.startsWith("wlan")) continue
                if (name in tetheredNames) continue
                if (!intf.isUp) continue
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val sAddr = addr.hostAddress ?: continue
                        if (sAddr == "0.0.0.0") continue
                        if (sAddr.startsWith("100.")) continue
                        if (isLikelyHotspotGateway(sAddr, name)) continue
                        return sAddr
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    private fun getWifiOrHotspotIp(): String {
        val apIp = findActiveApInterfaceIp()
        if (apIp != null) return apIp
        val wlan = findWlanClientIp()
        if (wlan != null) return wlan
        val fixed = findFixedHotspotIp()
        if (fixed != null) return fixed
        return HOTSPOT_DEFAULT_IP
    }

    fun getHotspotIpAddressCompat(): String {
        return getBestHotspotGatewayIp()
    }

    private fun isHotspotSubnet(ip: String): Boolean {
        if (ip.startsWith("192.168.43.")) return true
        if (ip.startsWith("192.168.137.")) return true
        if (ip.startsWith("192.168.")) {
            val last = ip.split(".").getOrNull(3)
            if (last == "1" || last == "254") return true
        }
        if (ip.startsWith("172.16.") || ip.startsWith("172.17.") || ip.startsWith("172.18.") ||
            ip.startsWith("172.19.") || ip.startsWith("172.20.") || ip.startsWith("172.21.") ||
            ip.startsWith("172.22.") || ip.startsWith("172.23.") || ip.startsWith("172.24.") ||
            ip.startsWith("172.25.") || ip.startsWith("172.26.") || ip.startsWith("172.27.") ||
            ip.startsWith("172.28.") || ip.startsWith("172.29.") || ip.startsWith("172.30.") ||
            ip.startsWith("172.31.")) {
            return true
        }
        return false
    }

    private fun isKnownCarrierIp(ip: String): Boolean {
        val tetheredNames = getTetheredInterfaceNames()
        val ipOnTethered = isIpOnTetheredInterface(ip, tetheredNames)
        if (ipOnTethered) return false
        return ip.startsWith("10.202.") || ip.startsWith("10.201.") || ip.startsWith("10.200.") ||
               ip.startsWith("10.192.") || ip.startsWith("10.199.") ||
               ip.startsWith("10.212.")
    }

    private fun getTetheredInterfaceNames(): Set<String> {
        return try {
            val cm = appContextRef?.get()?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptySet()
            val method = cm.javaClass.getDeclaredMethod("getTetheredIfaces")
            method.isAccessible = true
            val ifaces = method.invoke(cm) as? Array<*>
            ifaces?.mapNotNull { it?.toString() }?.toSet() ?: emptySet()
        } catch (_: Exception) { emptySet() }
    }

    private fun isIpOnTetheredInterface(ip: String, tetheredNames: Set<String>? = null): Boolean {
        val names = tetheredNames ?: getTetheredInterfaceNames()
        if (names.isEmpty()) return false
        return try {
            for (name in names) {
                val nif = NetworkInterface.getByName(name) ?: continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && addr.hostAddress == ip) return true
                }
            }
            false
        } catch (_: Exception) { false }
    }

    private fun isMobileDataIp(ip: String): Boolean {
        return isKnownCarrierIp(ip)
    }

    fun getAllLanIpAddresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val name = intf.name ?: continue
                if (name.startsWith("tun") || name.startsWith("rmnet") ||
                    name.startsWith("ppp") || name.startsWith("ccmni") ||
                    name.startsWith("v4-") || name == "lo" || name.startsWith("dummy") ||
                    name.startsWith("sit") || name.startsWith("ip6tnl") || name.startsWith("ifb") ||
                    name.startsWith("gre") || name.startsWith("ip_vti") || name.startsWith("ip6tnl") ||
                    name.startsWith("p2p") || name.startsWith("wifi-aware")) {
                    continue
                }
                if (!intf.isUp) continue
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val sAddr = addr.hostAddress ?: continue
                        if (sAddr == "0.0.0.0") continue
                        if (sAddr.startsWith("100.") && sAddr != VPN_VIRTUAL_IP) continue
                        result.add("$name:$sAddr")
                    }
                }
            }
        } catch (_: Exception) {}
        return result
    }

    fun getIPAddress(useVpnIp: Boolean = false): String {
        if (useVpnIp) return VPN_VIRTUAL_IP
        return getBestHotspotGatewayIp()
    }

    fun getBestClientFacingIp(): String {
        val tethered = findTetheredInterfaceIp()
        if (tethered != null) return tethered
        val apIp = findActiveApInterfaceIp()
        if (apIp != null) return apIp
        val fixed = findFixedHotspotIp()
        if (fixed != null) return fixed
        val wlanIp = findWlanClientIp()
        if (wlanIp != null) return wlanIp
        return HOTSPOT_DEFAULT_IP
    }

    fun getPublishableIp(): String? {
        val tethered = findTetheredInterfaceIp()
        if (tethered != null) return tethered
        val apIp = findActiveApInterfaceIp()
        if (apIp != null) return apIp
        val wlanIp = findWlanClientIp()
        if (wlanIp != null) return wlanIp
        return null
    }

    fun isHotspotActive(context: Context): Boolean {
        val apIp = findActiveApInterfaceIp()
        if (apIp != null) return true
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val method = cm.javaClass.getDeclaredMethod("getTetheredIfaces")
            method.isAccessible = true
            val ifaces = method.invoke(cm) as? Array<*>
            if (ifaces != null) {
                for (iface in ifaces) {
                    val name = iface?.toString() ?: continue
                    if (name.startsWith("wlan") || name.startsWith("ap")) {
                        try {
                            val nif = NetworkInterface.getByName(name)
                            if (nif != null && nif.isUp) {
                                for (addr in Collections.list(nif.inetAddresses)) {
                                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                        val ip = addr.hostAddress ?: continue
                                        if (!isKnownCarrierIp(ip) && ip != "0.0.0.0") return true
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isPublicIp(ip: String): Boolean {
        if (ip.startsWith("10.") || ip.startsWith("192.168.")) return false
        if (ip.startsWith("172.")) {
            val parts = ip.split(".")
            if (parts.size == 4) {
                val second = parts[1].toIntOrNull() ?: return false
                if (second in 16..31) return false
            }
        }
        if (ip.startsWith("127.") || ip.startsWith("100.") ||
            ip.startsWith("169.254.") || ip.startsWith("0.")) return false
        return true
    }

    fun dumpNetworkInterfaces(): String {
        val sb = StringBuilder()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces.sortedBy { it.name }) {
                val name = intf.name
                val up = if (intf.isUp) "UP" else "DOWN"
                val addrs = Collections.list(intf.inetAddresses)
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                if (addrs.isNotEmpty() || name.startsWith("wlan") || name.startsWith("ap") ||
                    name.startsWith("rmnet") || name.startsWith("tun") || name == "lo") {
                    sb.append("  $name($up): ${addrs.joinToString(",")}\n")
                }
            }
        } catch (e: Exception) {
            sb.append("  error: ${e.message}")
        }
        return sb.toString()
    }

    fun getDomainHttpsUrl(): String {
        return formatHttpsUrl(DOMAIN, HTTPS_SERVER_PORT)
    }

    fun isWifiConnected(context: Context): Boolean {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.isWifiEnabled && wm.connectionInfo.networkId != -1
        } catch (_: Exception) {
            false
        }
    }

}

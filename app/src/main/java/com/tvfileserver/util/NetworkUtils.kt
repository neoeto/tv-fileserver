package com.tvfileserver.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

object NetworkUtils {
    data class LanAddress(
        val interfaceName: String,
        val ip: String,
        val priority: Int
    ) {
        fun label(): String = when {
            interfaceName.startsWith("eth") -> "有线 ($ip)"
            interfaceName.startsWith("wlan") -> "Wi-Fi ($ip)"
            else -> "$interfaceName ($ip)"
        }
    }

    fun getLanIpv4Addresses(): List<LanAddress> {
        val result = ArrayList<LanAddress>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()

        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
            val name = nif.name.lowercase(Locale.ROOT)
            if (isIgnoredInterface(name)) continue

            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                val ip = addr.hostAddress ?: continue
                val priority = when {
                    name.startsWith("eth") && isPrivateIpv4(ip) -> 0
                    name.startsWith("wlan") && isPrivateIpv4(ip) -> 1
                    isPrivateIpv4(ip) -> 2
                    else -> 3
                }
                result.add(LanAddress(name, ip, priority))
            }
        }
        return result.sortedWith(compareBy<LanAddress> { it.priority }.thenBy { it.ip })
    }

    private fun isIgnoredInterface(name: String): Boolean =
        name.startsWith("tun") ||
            name.startsWith("tap") ||
            name.startsWith("ppp") ||
            name.startsWith("rmnet") ||
            name.startsWith("ccmni") ||
            name.startsWith("docker") ||
            name.startsWith("veth") ||
            name.startsWith("lo") ||
            name.startsWith("dummy")

    private fun isPrivateIpv4(ip: String): Boolean =
        ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            Regex("""^172\.(1[6-9]|2\d|3[0-1])\.""").containsMatchIn(ip)
}

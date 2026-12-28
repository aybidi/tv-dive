package dev.tvdive

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object Net {
    /** The box's address on the home network, e.g. 192.168.1.23, or null when it is offline. */
    fun localIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (ni in Collections.list(interfaces)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (address in Collections.list(ni.inetAddresses)) {
                    if (address !is Inet4Address || address.isLoopbackAddress) continue
                    val ip = address.hostAddress ?: continue
                    if (address.isSiteLocalAddress) return ip
                    if (fallback == null) fallback = ip
                }
            }
            return fallback
        } catch (e: Exception) {
            return null
        }
    }
}

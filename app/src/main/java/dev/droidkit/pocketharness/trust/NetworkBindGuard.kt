package dev.droidkit.pocketharness.trust

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkBindGuard {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "localhost")

    fun validateBindHost(host: String) {
        val normalized = host.trim()
        if (normalized.lowercase() in LOOPBACK_HOSTS) return
        if (isTailscaleCgnatIp(normalized)) return
        throw SecurityException(
            "Refusing unsafe bind host '$host'. Bind to 127.0.0.1 or a Tailscale 100.64.0.0/10 address."
        )
    }

    fun isTailscaleCgnatIp(host: String): Boolean {
        val octets = parseStrictIpv4(host) ?: return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    fun findTailscaleIp(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                val isUp = try {
                    networkInterface.isUp
                } catch (_: Exception) {
                    false
                }
                if (!isUp) continue

                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val hostAddress = address.hostAddress
                        if (hostAddress != null && isTailscaleCgnatIp(hostAddress)) {
                            return hostAddress
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseStrictIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            if (part.length > 1 && part.startsWith('0')) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[index] = value
        }
        return octets
    }
}

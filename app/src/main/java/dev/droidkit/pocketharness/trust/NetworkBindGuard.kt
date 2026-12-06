package dev.droidkit.pocketharness.trust

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkBindGuard {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "localhost")
    private val TAILSCALE_NAMED_INTERFACE = Regex("tailscale\\d*")
    private val ANDROID_VPN_TUN_INTERFACE = Regex("tun\\d+")

    /**
     * Tailscale interface detection heuristic. Android exposes interface names and VPN transport
     * metadata, but it does not expose which package owns another app's VpnService tunnel through
     * a public API. We therefore require both a tailnet CGNAT address and either Tailscale's
     * conventional tailscaleN name or Android's tunN VpnService naming. This intentionally rejects
     * CGNAT-looking addresses on ordinary Wi-Fi/ethernet interfaces; on Android it cannot by itself
     * prove that another VPN application did not create tunN.
     */
    internal fun isTailscaleInterface(name: String?, displayName: String?): Boolean {
        val normalizedName = name.orEmpty().trim().lowercase()
        val normalizedDisplayName = displayName.orEmpty().trim().lowercase()
        return TAILSCALE_NAMED_INTERFACE.matches(normalizedName) ||
            TAILSCALE_NAMED_INTERFACE.matches(normalizedDisplayName) ||
            ANDROID_VPN_TUN_INTERFACE.matches(normalizedName)
    }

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
                if (!isTailscaleInterface(networkInterface.name, networkInterface.displayName)) continue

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

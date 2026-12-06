package dev.droidkit.pocketharness.trust

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkBindGuard {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "localhost")
    private val TAILSCALE_NAMED_INTERFACE = Regex("tailscale\\d*")
    private val ANDROID_VPN_TUN_INTERFACE = Regex("tun\\d+")
    private val VPN_OWNER_UID = Regex("owneruid\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val NETWORK_AGENT_START = Regex("NetworkAgentInfo\\{")

    data class TailscaleOwnershipVerification(
        val verified: Boolean,
        val reason: String
    ) {
        companion object {
            fun verified(ownerUid: Int): TailscaleOwnershipVerification = TailscaleOwnershipVerification(
                verified = true,
                reason = "Active VPN owner uid $ownerUid matches Tailscale"
            )

            fun failure(reason: String): TailscaleOwnershipVerification = TailscaleOwnershipVerification(
                verified = false,
                reason = reason
            )
        }
    }

    /**
     * Tailscale interface candidate detection. We require both a tailnet CGNAT address and either
     * Tailscale's conventional tailscaleN name or Android's tunN VpnService naming. This only finds
     * candidate addresses: because any VPN application can create tunN, callers enabling remote
     * access must separately prove ownership with verifyTailscaleVpnOwnership before binding.
     */
    internal fun isTailscaleInterface(name: String?, displayName: String?): Boolean {
        val normalizedName = name.orEmpty().trim().lowercase()
        val normalizedDisplayName = displayName.orEmpty().trim().lowercase()
        return TAILSCALE_NAMED_INTERFACE.matches(normalizedName) ||
            TAILSCALE_NAMED_INTERFACE.matches(normalizedDisplayName) ||
            ANDROID_VPN_TUN_INTERFACE.matches(normalizedName)
    }

    fun verifyTailscaleVpnOwnership(
        dumpsysConnectivity: String?,
        tailscalePackageUid: Int?
    ): TailscaleOwnershipVerification {
        if (tailscalePackageUid == null) {
            return TailscaleOwnershipVerification.failure(
                "Tailscale app uid is unavailable; is com.tailscale.ipn installed for this user?"
            )
        }
        if (dumpsysConnectivity.isNullOrBlank()) {
            return TailscaleOwnershipVerification.failure(
                "Shizuku connectivity dump is unavailable, so VPN ownership cannot be proven"
            )
        }
        val ownerUids = parseVpnOwnerUids(dumpsysConnectivity)
        if (ownerUids.isEmpty()) {
            return TailscaleOwnershipVerification.failure(
                "No active VPN owner uid was found in the connectivity dump"
            )
        }
        if (ownerUids.size != 1) {
            return TailscaleOwnershipVerification.failure(
                "Multiple active VPN owner uids were found, so the tunneled network owner is ambiguous"
            )
        }
        if (tailscalePackageUid !in ownerUids) {
            return TailscaleOwnershipVerification.failure(
                "The active VPN is owned by a different application uid"
            )
        }
        return TailscaleOwnershipVerification.verified(tailscalePackageUid)
    }

    internal fun parseVpnOwnerUids(dumpsysText: String): Set<Int> {
        val ownerUids = mutableSetOf<Int>()

        fun collectFromVpnBlock(block: String) {
            if (!block.contains("type: VPN[") && !block.contains("Transports: VPN")) return
            ownerUids += VPN_OWNER_UID.findAll(block).mapNotNull { match ->
                match.groupValues.getOrNull(1)?.toIntOrNull()
            }
        }

        val agentStarts = NETWORK_AGENT_START.findAll(dumpsysText).map { match -> match.range.first }.toList()
        agentStarts.forEachIndexed { index, start ->
            val end = agentStarts.getOrNull(index + 1) ?: dumpsysText.length
            collectFromVpnBlock(dumpsysText.substring(start, end))
        }

        // Some Android versions print vpn_management/capability lines rather than a single
        // NetworkAgentInfo block. Accept only lines that themselves identify VPN transport.
        dumpsysText.lineSequence().forEach { line ->
            if (line.contains("type: VPN[") || line.contains("Transports: VPN")) {
                ownerUids += VPN_OWNER_UID.findAll(line).mapNotNull { match ->
                    match.groupValues.getOrNull(1)?.toIntOrNull()
                }
            }
        }
        return ownerUids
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

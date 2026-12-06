package dev.droidkit.pocketharness.trust

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

class TokenAuthManager(
    private val secureRandom: SecureRandom = SecureRandom()
) {
    private val lock = Any()
    private var currentToken: String = generateToken()

    fun getPairingToken(): String = synchronized(lock) { currentToken }

    fun rotateToken(): String = synchronized(lock) {
        generateToken().also { generated -> currentToken = generated }
    }

    fun validateBearerToken(headerOrToken: String?): Boolean {
        val presented = extractToken(headerOrToken) ?: return false
        return synchronized(lock) {
            val presentedDigest = sha256(presented)
            val expectedDigest = sha256(currentToken)
            MessageDigest.isEqual(presentedDigest, expectedDigest)
        }
    }

    fun validateToken(headerOrToken: String?): Boolean = validateBearerToken(headerOrToken)

    private fun extractToken(headerOrToken: String?): String? {
        val trimmed = headerOrToken?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
            trimmed.substring("Bearer ".length).trim().takeIf { it.isNotEmpty() }
        } else {
            trimmed
        }
    }

    private fun generateToken(): String {
        val entropy = ByteArray(32)
        secureRandom.nextBytes(entropy)
        return "dk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy)
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
}

package dev.droidkit.pocketharness.trust

import java.security.MessageDigest
import java.security.SecureRandom
import java.io.File
import java.util.Base64

class TokenAuthManager(
    private val secureRandom: SecureRandom = SecureRandom(),
    private val ownerTokenFile: File? = null,
    // App-private file holding the agent pairing token, so paired clients survive process restarts
    // and reboots. Rotation rewrites it. Null keeps the token in memory only (tests).
    private val pairingTokenFile: File? = null
) {
    private val lock = Any()
    private var currentToken: String = pairingTokenFile?.let(::loadOrCreatePairingToken) ?: generateToken()
    private val ownerToken: String? = ownerTokenFile?.let(::loadOrCreateOwnerToken)

    fun getPairingToken(): String = synchronized(lock) { currentToken }

    fun rotateToken(): String = synchronized(lock) {
        generateToken().also { generated ->
            currentToken = generated
            pairingTokenFile?.let { writePrivate(it, generated) }
        }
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

    fun validateOwnerToken(headerOrToken: String?): Boolean {
        val presented = extractToken(headerOrToken) ?: return false
        val expected = ownerToken ?: return false
        return synchronized(lock) {
            MessageDigest.isEqual(sha256(presented), sha256(expected))
        }
    }

    private fun loadOrCreatePairingToken(file: File): String {
        if (file.isFile) {
            file.readText().trim().takeIf { it.isNotEmpty() && !it.contains(' ') }?.let { return it }
        }
        return generateToken().also { writePrivate(file, it) }
    }

    private fun writePrivate(file: File, value: String) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(value)
            file.setReadable(false, false)
            file.setReadable(true, true)
        }
    }

    private fun loadOrCreateOwnerToken(file: File): String = synchronized(lock) {
        if (file.isFile) {
            file.readText().trim().takeIf { it.isNotEmpty() }?.let { return@synchronized it }
        }
        val token = "dk_owner_" + Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(32).also(secureRandom::nextBytes)
        )
        file.parentFile?.mkdirs()
        file.writeText(token)
        file.setReadable(false, false)
        file.setReadable(true, true)
        token
    }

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

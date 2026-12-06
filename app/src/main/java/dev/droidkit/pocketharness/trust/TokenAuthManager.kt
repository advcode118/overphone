package dev.droidkit.pocketharness.trust

import java.security.MessageDigest
import java.security.SecureRandom
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import java.util.UUID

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
    private val sessionTokens = mutableMapOf<String, String>()

    fun getPairingToken(): String = synchronized(lock) { currentToken }

    fun rotateToken(): String = synchronized(lock) {
        val generated = generateToken()
        pairingTokenFile?.let { writePrivate(it, generated) }
        currentToken = generated
        generated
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

    fun issueSessionToken(sessionId: String): String = synchronized(lock) {
        generateToken(prefix = "dk_session_").also { token ->
            sessionTokens[token] = sessionId
        }
    }

    fun validateSessionToken(headerOrToken: String?): String? {
        val presented = extractToken(headerOrToken) ?: return null
        val presentedDigest = sha256(presented)
        return synchronized(lock) {
            sessionTokens.entries.firstOrNull { (token, _) ->
                MessageDigest.isEqual(presentedDigest, sha256(token))
            }?.value
        }
    }

    fun revokeSessionToken(sessionId: String) {
        synchronized(lock) {
            val tokens = sessionTokens.filterValues { it == sessionId }.keys
            tokens.forEach(sessionTokens::remove)
        }
    }

    private fun loadOrCreatePairingToken(file: File): String {
        if (file.isFile) {
            file.readText().trim().takeIf { it.isNotEmpty() && !it.contains(' ') }?.let { return it }
        }
        return generateToken().also { writePrivate(file, it) }
    }

    private fun writePrivate(file: File, value: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Cannot create token directory: $parent")
        }
        val temporary = File(parent ?: File("."), ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            Files.write(temporary.toPath(), value.toByteArray(Charsets.UTF_8))
            restrictToOwner(temporary)
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            restrictToOwner(file)
        } catch (failure: Throwable) {
            temporary.delete()
            throw failure
        }
    }

    private fun restrictToOwner(file: File) {
        if (file.toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(
                file.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            )
        } else {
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

    private fun generateToken(prefix: String = "dk_"): String {
        val entropy = ByteArray(32)
        secureRandom.nextBytes(entropy)
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy)
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
}

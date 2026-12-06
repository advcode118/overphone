package dev.droidkit.pocketharness.audit

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

class ScreenshotStore(rootDir: File) {
    constructor(rootDir: String) : this(File(rootDir))

    private val canonicalRoot: File = rootDir.canonicalFile

    val rootDir: File
        get() = canonicalRoot

    fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String {
        val safeSessionId = sanitizePathComponent(sessionId, fallback = "session")
        val safeLabel = sanitizePathComponent(label, fallback = "screenshot")
        val screenshotsDir = File(canonicalRoot, SCREENSHOTS_DIR_NAME)
        val sessionDir = File(screenshotsDir, safeSessionId)
        if (!sessionDir.mkdirs() && !sessionDir.isDirectory) {
            throw IOException("Unable to create screenshot directory: ${sessionDir.absolutePath}")
        }

        var timestamp = System.currentTimeMillis()
        while (true) {
            val outputFile = File(sessionDir, "${timestamp}_$safeLabel.png")
            try {
                Files.write(
                    outputFile.toPath(),
                    pngBytes,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
                )
                return outputFile.canonicalFile.absolutePath
            } catch (_: FileAlreadyExistsException) {
                timestamp++
            }
        }
    }

    fun loadScreenshotBytes(path: String): ByteArray? {
        if (path.isBlank()) return null
        return try {
            val rawFile = File(path)
            val resolvedFile = if (rawFile.isAbsolute) rawFile else File(canonicalRoot, path)
            val canonicalFile = resolvedFile.canonicalFile
            if (!isInsideRoot(canonicalFile) || !canonicalFile.isFile) {
                null
            } else {
                canonicalFile.readBytes()
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun screenshotSha256(path: String): String? =
        loadScreenshotBytes(path)?.let { bytes ->
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
        }

    private fun isInsideRoot(file: File): Boolean {
        val rootPath = canonicalRoot.toPath()
        val filePath = file.toPath()
        return filePath != rootPath && filePath.startsWith(rootPath)
    }

    private fun sanitizePathComponent(raw: String, fallback: String): String {
        val sanitized = raw.map { char ->
            if (char.isLetterOrDigit() || char == '-' || char == '_') char else '_'
        }.joinToString(separator = "").take(MAX_COMPONENT_LENGTH)
        return sanitized.ifBlank { fallback }
    }

    companion object {
        const val SCREENSHOTS_DIR_NAME = "audit_screenshots"
        private const val MAX_COMPONENT_LENGTH = 80
    }
}

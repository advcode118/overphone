package dev.droidkit.pocketharness.audit

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class AuditChainAnchor(
    val entryCount: Int,
    val headHash: String
)

class AuditChainAnchorStore(private val anchorFile: File) {
    private val brokenMarkerFile: File
        get() = File(anchorFile.parentFile ?: File("."), BROKEN_MARKER_FILE_NAME)

    @Synchronized
    fun read(): AuditChainAnchor? {
        if (!anchorFile.isFile) return null
        val lines = try {
            anchorFile.readLines()
        } catch (_: IOException) {
            return INVALID_ANCHOR
        } catch (_: SecurityException) {
            return INVALID_ANCHOR
        }

        val values = lines.mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()
        val count = values["count"]?.toIntOrNull()
        val headHash = values["headHash"]
        return if (
            values["version"] == "1" &&
            count != null &&
            count >= 0 &&
            headHash != null &&
            headHash.matches(HEX_SHA256)
        ) {
            AuditChainAnchor(count, headHash)
        } else {
            INVALID_ANCHOR
        }
    }

    @Synchronized
    fun write(anchor: AuditChainAnchor) {
        writeTextAtomically(
            targetFile = anchorFile,
            text = buildString {
                append("version=1\n")
                append("count=").append(anchor.entryCount).append('\n')
                append("headHash=").append(anchor.headHash).append('\n')
            }
        )
    }

    @Synchronized
    fun isChainBroken(): Boolean = brokenMarkerFile.isFile

    @Synchronized
    fun markChainBroken() {
        writeTextAtomically(
            targetFile = brokenMarkerFile,
            text = "version=1\nbroken=1\n"
        )
    }

    @Synchronized
    fun clearChainBroken() {
        Files.deleteIfExists(brokenMarkerFile.toPath())
    }

    private fun writeTextAtomically(targetFile: File, text: String) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Unable to create audit anchor directory: ${parent.absolutePath}")
        }
        val tempFile = File(parent ?: File("."), targetFile.name + ".tmp")
        tempFile.writeText(text)
        tempFile.setReadable(false, false)
        tempFile.setReadable(true, true)
        try {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
        targetFile.setReadable(false, false)
        targetFile.setReadable(true, true)
    }

    companion object {
        fun forRootDir(rootDir: File): AuditChainAnchorStore = AuditChainAnchorStore(File(rootDir, ANCHOR_FILE_NAME))

        const val ANCHOR_FILE_NAME = "audit_chain_anchor.txt"
        const val BROKEN_MARKER_FILE_NAME = "audit_chain_broken.txt"
        private val HEX_SHA256 = Regex("[0-9a-f]{64}")
        private val INVALID_ANCHOR = AuditChainAnchor(entryCount = -1, headHash = "")
    }
}

package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.DroidKitJson
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

class TrustStateStore(private val stateFile: File) {

    data class State(
        val killSwitchActive: Boolean = false,
        val ownerDenylistedPackages: Set<String> = emptySet(),
        val credentialRestrictions: Map<String, CredentialRestrictionState> = emptyMap()
    )

    @Serializable
    data class CredentialRestrictionState(
        val taintedByInjection: Boolean = false,
        val taintReason: String? = null,
        val budgetExhausted: Boolean = false
    )

    @Serializable
    private data class PersistedState(
        val version: Int = 2,
        val killSwitchActive: Boolean = false,
        val ownerDenylistedPackages: Set<String> = emptySet(),
        val credentialRestrictions: Map<String, CredentialRestrictionState> = emptyMap()
    )

    @Synchronized
    fun load(): State {
        if (!stateFile.isFile) return State()
        return try {
            val persisted = DroidKitJson.json.decodeFromString<PersistedState>(stateFile.readText())
            if (persisted.version in 1..2) {
                State(
                    killSwitchActive = persisted.killSwitchActive,
                    ownerDenylistedPackages = persisted.ownerDenylistedPackages
                        .map { packageName -> packageName.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .toSet(),
                    credentialRestrictions = persisted.credentialRestrictions
                )
            } else {
                FAIL_CLOSED_STATE
            }
        } catch (_: Exception) {
            FAIL_CLOSED_STATE
        }
    }

    @Synchronized
    fun save(state: State) {
        val parent = stateFile.parentFile
        if (parent != null && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Unable to create trust state directory: ${parent.absolutePath}")
        }
        val tempFile = File(parent ?: File("."), stateFile.name + ".tmp")
        tempFile.writeText(
            DroidKitJson.json.encodeToString(
                PersistedState(
                    killSwitchActive = state.killSwitchActive,
                    ownerDenylistedPackages = state.ownerDenylistedPackages,
                    credentialRestrictions = state.credentialRestrictions
                )
            )
        )
        tempFile.setReadable(false, false)
        tempFile.setReadable(true, true)
        try {
            Files.move(
                tempFile.toPath(),
                stateFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tempFile.toPath(),
                stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
        stateFile.setReadable(false, false)
        stateFile.setReadable(true, true)
    }

    companion object {
        fun forRootDir(rootDir: File): TrustStateStore = TrustStateStore(File(rootDir, STATE_FILE_NAME))

        const val STATE_FILE_NAME = "trust_state.json"
        private val FAIL_CLOSED_STATE = State(killSwitchActive = true)
    }
}

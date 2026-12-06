package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class TrustStatePersistenceTest {
    @Test
    fun `default denylisted packages are locked and cannot be removed`() {
        val engine = DroidKitTrustEngine()
        val baseline = PolicyRules.DEFAULT_DENYLISTED_PACKAGES.first()

        assertTrue(engine.isDenylistedPackageLocked(baseline))
        engine.removeDenylistedPackage(baseline)

        assertTrue(engine.denylistedPackages.value.contains(baseline))
    }

    @Test
    fun `owner added denylist entry is removable and survives process recreation`() {
        val directory = Files.createTempDirectory("trust-state-denylist").toFile()
        try {
            val store = TrustStateStore.forRootDir(directory)
            val first = DroidKitTrustEngine(trustStateStore = store)
            first.addDenylistedPackage("COM.Example.OwnerBank")

            val restarted = DroidKitTrustEngine(trustStateStore = store)
            assertTrue(restarted.denylistedPackages.value.contains("com.example.ownerbank"))
            restarted.createOrGetSession("session", "agent")
            val denied = restarted.evaluateToolCall(
                ToolExecutionRequest(
                    sessionId = "session",
                    agentName = "agent",
                    toolName = "open_app",
                    args = mapOf("package" to "com.example.ownerbank")
                )
            )
            assertEquals(PolicyDecision.HARD_DENY, denied.decision)

            assertFalse(restarted.isDenylistedPackageLocked("com.example.ownerbank"))
            restarted.removeDenylistedPackage("com.example.ownerbank")
            assertFalse(restarted.denylistedPackages.value.contains("com.example.ownerbank"))
            assertFalse(
                DroidKitTrustEngine(trustStateStore = store)
                    .denylistedPackages.value.contains("com.example.ownerbank")
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `kill switch latch survives process recreation until explicitly reset`() {
        val directory = Files.createTempDirectory("trust-state-kill-switch").toFile()
        try {
            val store = TrustStateStore.forRootDir(directory)
            DroidKitTrustEngine(trustStateStore = store).triggerKillSwitch("test panic")

            val restarted = DroidKitTrustEngine(trustStateStore = store)
            assertTrue(restarted.killSwitchActive.value)
            restarted.createOrGetSession("session", "agent")
            val evaluation = restarted.evaluateToolCall(
                ToolExecutionRequest(sessionId = "session", agentName = "agent", toolName = "read_screen")
            )
            assertEquals(PolicyDecision.HARD_DENY, evaluation.decision)

            restarted.resetKillSwitch()
            assertFalse(DroidKitTrustEngine(trustStateStore = store).killSwitchActive.value)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `corrupt persisted trust state fails closed`() {
        val directory = Files.createTempDirectory("trust-state-corrupt").toFile()
        try {
            File(directory, TrustStateStore.STATE_FILE_NAME).writeText("not json")

            assertTrue(DroidKitTrustEngine(trustStateStore = TrustStateStore.forRootDir(directory)).killSwitchActive.value)
        } finally {
            directory.deleteRecursively()
        }
    }
}

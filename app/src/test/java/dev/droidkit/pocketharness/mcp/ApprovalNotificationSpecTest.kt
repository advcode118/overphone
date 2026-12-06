package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.RiskCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalNotificationSpecTest {
    @Test
    fun `approval notification has no approval-resolving actions`() {
        val spec = approvalNotificationSpec(
            ApprovalRequest(
                id = "approval-1",
                sessionId = "session-1",
                agentName = "agent",
                toolName = "send_sms",
                argsJson = "{}",
                riskCategory = RiskCategory.MESSAGING,
                summary = "Approve sending or replying to a message?",
                reason = "Sending or replying to a message requires explicit on-device approval"
            )
        )

        assertTrue(spec.actionTitles.isEmpty())
        assertEquals("Approve send_sms?", spec.title)
        assertTrue(spec.expandedText.contains("explicit on-device approval"))
    }
}

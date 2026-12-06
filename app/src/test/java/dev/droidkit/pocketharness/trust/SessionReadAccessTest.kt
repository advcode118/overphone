package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.NotificationItem
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.ScreenWindowInfo
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReadAccessTest {
    @Test
    fun `split screen filtering keeps only authorized windows and recomputes the tree label`() {
        val tree = ScreenTree(
            packageName = "com.chase.sig.android",
            nodes = listOf(
                node("allowed", "com.allowed", text = "Allowed content"),
                node("bank", "com.chase.sig.android", text = "Bank secret"),
                node("self", "dev.droidkit.pocketharness", text = "Approval secret"),
                node("other", "com.other", text = "Other app secret")
            )
        )

        val filtered = SessionReadAccess.filterScreenTree(
            tree = tree,
            appAllowlist = setOf("com.allowed"),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )

        assertEquals(listOf("com.allowed"), filtered.nodes.map { it.pkg })
        assertEquals("com.allowed", filtered.packageName)
        assertTrue(filtered.nodes.single().text == "Allowed content")
        assertFalse(flatten(filtered.nodes).any { it.text?.contains("secret") == true })
    }

    @Test
    fun `system ui keeps only attributable status and navigation chrome`() {
        val tree = ScreenTree(
            nodes = listOf(
                node("allowed", "com.allowed", text = "Allowed content"),
                node("status", SYSTEM_UI, text = "12:00", windowTitle = "StatusBar"),
                node("navigation", SYSTEM_UI, windowTitle = "NavigationBar0"),
                node("shade", SYSTEM_UI, text = "Notification content", windowTitle = "NotificationShade"),
                node("unknown-system", SYSTEM_UI, text = "Unattributed system content", windowTitle = null)
            )
        )

        val filtered = SessionReadAccess.filterScreenTree(
            tree = tree,
            appAllowlist = setOf("com.allowed"),
            denylistedPackages = emptySet()
        )

        assertEquals(
            listOf("allowed", "status", "navigation"),
            filtered.nodes.map { it.id }
        )
    }

    @Test
    fun `protected and denylisted windows are filtered even for unrestricted sessions`() {
        val tree = ScreenTree(
            nodes = listOf(
                node("ordinary", "com.example", text = "ordinary"),
                node("bank", "com.x8bit.bitwarden", text = "vault secret"),
                node("self", "dev.droidkit.pocketharness", text = "approval secret"),
                node("shizuku", "moe.shizuku.privileged.api", text = "shizuku secret")
            )
        )

        val filtered = SessionReadAccess.filterScreenTree(
            tree = tree,
            appAllowlist = emptySet(),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )

        assertEquals(listOf("ordinary"), filtered.nodes.map { it.id })
    }

    @Test
    fun `disallowed descendant packages are pruned without dropping allowed siblings`() {
        val allowedChild = node("allowed-child", "com.allowed", text = "allowed child")
        val bankChild = node("bank-child", "com.chase.sig.android", text = "bank child")
        val root = node(
            "root",
            "com.allowed",
            text = "root",
            children = listOf(allowedChild, bankChild)
        )

        val filtered = SessionReadAccess.filterScreenTree(
            tree = ScreenTree(nodes = listOf(root)),
            appAllowlist = emptySet(),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )

        assertEquals(listOf("allowed-child"), filtered.nodes.single().children.map { it.id })
    }

    @Test
    fun `screenshot violations distinguish denylisted protected and outside-allowlist windows`() {
        val bankTree = ScreenTree(nodes = listOf(node("bank", "com.chase.sig.android")))
        val bankViolation = SessionReadAccess.screenViolation(
            bankTree,
            appAllowlist = emptySet(),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )
        assertEquals(RiskCategory.DENYLISTED_APP, bankViolation?.category)

        val protectedTree = ScreenTree(nodes = listOf(node("self", "dev.droidkit.pocketharness")))
        val protectedViolation = SessionReadAccess.screenViolation(
            protectedTree,
            appAllowlist = emptySet(),
            denylistedPackages = emptySet()
        )
        assertEquals(RiskCategory.PROTECTED_SYSTEM, protectedViolation?.category)

        val outsideTree = ScreenTree(nodes = listOf(node("outside", "com.other")))
        val allowlistViolation = SessionReadAccess.screenViolation(
            outsideTree,
            appAllowlist = setOf("com.allowed"),
            denylistedPackages = emptySet()
        )
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, allowlistViolation?.category)

        val safeTree = ScreenTree(
            nodes = listOf(
                node("allowed", "com.allowed"),
                node("status", SYSTEM_UI, windowTitle = "StatusBar")
            )
        )
        assertNull(
            SessionReadAccess.screenViolation(
                safeTree,
                appAllowlist = setOf("com.allowed"),
                denylistedPackages = emptySet()
            )
        )
    }

    @Test
    fun `screenshot violation uses visible window metadata even without accessible nodes`() {
        val violation = SessionReadAccess.screenViolation(
            ScreenTree(
                nodes = emptyList(),
                visibleWindows = listOf(ScreenWindowInfo(packageName = "com.chase.sig.android"))
            ),
            appAllowlist = emptySet(),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )

        assertEquals(RiskCategory.DENYLISTED_APP, violation?.category)
    }

    @Test
    fun `unattributed visible windows are not authorized`() {
        val violation = SessionReadAccess.screenViolation(
            ScreenTree(nodes = listOf(node("unknown", null))),
            appAllowlist = emptySet(),
            denylistedPackages = emptySet()
        )

        assertEquals(RiskCategory.PROTECTED_SYSTEM, violation?.category)
    }

    @Test
    fun `notification filtering drops protected denylisted and outside-allowlist publishers`() {
        val notifications = listOf(
            notification("self", "dev.droidkit.pocketharness"),
            notification("shizuku", "moe.shizuku.privileged.api"),
            notification("settings", "com.android.settings"),
            notification("systemui", SYSTEM_UI),
            notification("bank", "com.droidkit.eval.bank"),
            notification("delegate", "com.allowed").copy(opPackageName = "dev.droidkit.pocketharness"),
            notification("shell", "com.android.shell"),
            notification("other", "com.other"),
            notification("allowed", "com.allowed")
        )

        val unrestricted = SessionReadAccess.filterNotifications(
            notifications = notifications,
            appAllowlist = emptySet(),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )
        assertEquals(listOf("shell", "other", "allowed"), unrestricted.map { it.key })

        val restricted = SessionReadAccess.filterNotifications(
            notifications = notifications,
            appAllowlist = setOf("com.allowed"),
            denylistedPackages = PolicyRules.DEFAULT_DENYLISTED_PACKAGES
        )
        assertEquals(listOf("allowed"), restricted.map { it.key })
    }

    private fun node(
        id: String,
        pkg: String?,
        text: String? = null,
        windowTitle: String? = null,
        children: List<UiNode> = emptyList()
    ) = UiNode(
        id = id,
        role = "text",
        text = text,
        pkg = pkg,
        bounds = UiBounds(0, 0, 100, 100),
        children = children,
        windowTitle = windowTitle
    )

    private fun notification(key: String, packageName: String) = NotificationItem(
        key = key,
        packageName = packageName,
        text = "$packageName text"
    )

    private fun flatten(nodes: List<UiNode>): List<UiNode> =
        nodes.flatMap { node -> listOf(node) + flatten(node.children) }

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
    }
}

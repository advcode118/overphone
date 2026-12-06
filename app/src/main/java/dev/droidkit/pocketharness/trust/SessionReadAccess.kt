package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.NotificationItem
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.ScreenWindowInfo
import dev.droidkit.pocketharness.core.UiNode

object SessionReadAccess {
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private val SAFE_SYSTEM_UI_TITLE_PREFIXES = listOf("statusbar", "navigationbar")

    data class Violation(
        val packageName: String?,
        val category: RiskCategory,
        val reason: String
    )

    private data class AccessContext(
        val allowlist: Set<String>,
        val denylist: Set<String>
    ) {
        val restricted: Boolean = allowlist.isNotEmpty()
    }

    fun filterScreenTree(
        tree: ScreenTree,
        appAllowlist: Set<String>,
        denylistedPackages: Set<String>
    ): ScreenTree {
        val context = accessContext(appAllowlist, denylistedPackages)
        val filteredNodes = tree.nodes.mapNotNull { filterWindowRoot(it, context) }
        return tree.copy(
            packageName = selectPackageLabel(tree.packageName, filteredNodes),
            nodes = filteredNodes
        )
    }

    fun screenViolation(
        tree: ScreenTree,
        appAllowlist: Set<String>,
        denylistedPackages: Set<String>
    ): Violation? {
        val context = accessContext(appAllowlist, denylistedPackages)
        tree.visibleWindows.firstNotNullOfOrNull { visibleWindowViolation(it, context) }?.let { return it }
        return tree.nodes.firstNotNullOfOrNull { windowViolation(it, context) }
    }

    fun filterNotifications(
        notifications: List<NotificationItem>,
        appAllowlist: Set<String>,
        denylistedPackages: Set<String>
    ): List<NotificationItem> = notifications.filter {
        notificationPublishersViolation(
            packageName = it.packageName,
            opPackageName = it.opPackageName,
            appAllowlist = appAllowlist,
            denylistedPackages = denylistedPackages
        ) == null
    }

    fun notificationPublishersViolation(
        packageName: String?,
        opPackageName: String?,
        appAllowlist: Set<String>,
        denylistedPackages: Set<String>
    ): Violation? =
        notificationPublisherViolation(packageName, appAllowlist, denylistedPackages)
            ?: opPackageName?.let {
                notificationPublisherViolation(it, appAllowlist, denylistedPackages)
            }

    fun notificationPublisherViolation(
        packageName: String?,
        appAllowlist: Set<String>,
        denylistedPackages: Set<String>
    ): Violation? {
        val context = accessContext(appAllowlist, denylistedPackages)
        val publisher = normalizePackage(packageName) ?: return Violation(
            packageName = null,
            category = RiskCategory.PROTECTED_SYSTEM,
            reason = "Notification publisher could not be attributed"
        )

        if (PolicyRules.isProtectedNotificationPublisher(publisher)) {
            return Violation(
                packageName = publisher,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Notifications published by protected system component $publisher are forbidden"
            )
        }
        if (publisher in context.denylist) {
            return Violation(
                packageName = publisher,
                category = RiskCategory.DENYLISTED_APP,
                reason = "Notifications published by denylisted application $publisher are forbidden"
            )
        }
        if (context.restricted && publisher !in context.allowlist) {
            return Violation(
                packageName = publisher,
                category = RiskCategory.ALLOWLIST_VIOLATION,
                reason = "Notification publisher $publisher is outside this session's app allowlist"
            )
        }
        return null
    }

    private fun filterWindowRoot(root: UiNode, context: AccessContext): UiNode? {
        val rootPackage = normalizePackage(root.pkg) ?: return null
        val systemUi = isSystemUi(rootPackage)
        val safeSystemUiChrome = systemUi && isSafeSystemUiChrome(root)

        if (systemUi) {
            if (!safeSystemUiChrome) return null
        } else if (windowPackageViolation(rootPackage, context) != null) {
            return null
        }

        return filterNode(root, rootPackage, context, systemUiChromeRoot = safeSystemUiChrome)
    }

    private fun filterNode(
        node: UiNode,
        inheritedPackage: String?,
        context: AccessContext,
        systemUiChromeRoot: Boolean
    ): UiNode? {
        val packageName = normalizePackage(node.pkg) ?: inheritedPackage ?: return null
        val exemptSystemUiChrome = systemUiChromeRoot && packageName == SYSTEM_UI_PACKAGE
        if (!exemptSystemUiChrome && windowPackageViolation(packageName, context) != null) return null

        val filteredChildren = node.children.mapNotNull {
            filterNode(it, packageName, context, systemUiChromeRoot)
        }
        return node.copy(pkg = packageName, children = filteredChildren)
    }

    private fun visibleWindowViolation(window: ScreenWindowInfo, context: AccessContext): Violation? {
        val packageName = normalizePackage(window.packageName) ?: return unattributedViolation(context)
        if (isSystemUi(packageName)) {
            if (!isSafeSystemUiTitle(window.title)) return unsafeSystemUiViolation(window.title, context)
            return null
        }
        return windowPackageViolation(packageName, context)
    }

    private fun windowViolation(root: UiNode, context: AccessContext): Violation? {
        val rootPackage = normalizePackage(root.pkg) ?: return unattributedViolation(context)
        val systemUi = isSystemUi(rootPackage)
        val safeSystemUiChrome = systemUi && isSafeSystemUiChrome(root)

        if (systemUi) {
            if (!safeSystemUiChrome) return unsafeSystemUiViolation(root.windowTitle, context)
        } else {
            windowPackageViolation(rootPackage, context)?.let { return it }
        }

        return firstNodeViolation(root, rootPackage, context, systemUiChromeRoot = safeSystemUiChrome)
    }

    private fun firstNodeViolation(
        node: UiNode,
        inheritedPackage: String?,
        context: AccessContext,
        systemUiChromeRoot: Boolean
    ): Violation? {
        val packageName = normalizePackage(node.pkg) ?: inheritedPackage
            ?: return unattributedViolation(context)
        val exemptSystemUiChrome = systemUiChromeRoot && packageName == SYSTEM_UI_PACKAGE
        if (!exemptSystemUiChrome) {
            windowPackageViolation(packageName, context)?.let { return it }
        }

        return node.children.firstNotNullOfOrNull {
            firstNodeViolation(it, packageName, context, systemUiChromeRoot)
        }
    }

    private fun windowPackageViolation(packageName: String, context: AccessContext): Violation? {
        if (packageName in PolicyRules.PROTECTED_PACKAGES) {
            return Violation(
                packageName = packageName,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Screen content from protected system component $packageName is forbidden"
            )
        }
        if (packageName in context.denylist) {
            return Violation(
                packageName = packageName,
                category = RiskCategory.DENYLISTED_APP,
                reason = "Screen content from denylisted application $packageName is forbidden"
            )
        }
        if (context.restricted && packageName !in context.allowlist) {
            return Violation(
                packageName = packageName,
                category = RiskCategory.ALLOWLIST_VIOLATION,
                reason = "Screen content from $packageName is outside this session's app allowlist"
            )
        }
        return null
    }

    private fun unattributedViolation(context: AccessContext): Violation = Violation(
        packageName = null,
        category = if (context.restricted) RiskCategory.ALLOWLIST_VIOLATION else RiskCategory.PROTECTED_SYSTEM,
        reason = "A visible window could not be attributed to an authorized package"
    )

    private fun unsafeSystemUiViolation(rawTitle: String?, context: AccessContext): Violation {
        val title = rawTitle?.takeIf { it.isNotBlank() } ?: "untitled"
        return Violation(
            packageName = SYSTEM_UI_PACKAGE,
            category = if (context.restricted) RiskCategory.ALLOWLIST_VIOLATION else RiskCategory.PROTECTED_SYSTEM,
            reason = "System UI window '$title' cannot be attributed to a single authorized app and may expose notification content"
        )
    }

    private fun isSafeSystemUiChrome(node: UiNode): Boolean = isSafeSystemUiTitle(node.windowTitle)

    private fun isSafeSystemUiTitle(title: String?): Boolean {
        val compactTitle = title
            ?.lowercase()
            ?.filter { it.isLetterOrDigit() }
            .orEmpty()
        return SAFE_SYSTEM_UI_TITLE_PREFIXES.any { compactTitle.startsWith(it) }
    }

    private fun isSystemUi(packageName: String): Boolean = packageName == SYSTEM_UI_PACKAGE

    private fun selectPackageLabel(currentPackage: String?, nodes: List<UiNode>): String? {
        val remainingPackages = nodes.mapNotNull { normalizePackage(it.pkg) }.distinct()
        val normalizedCurrent = normalizePackage(currentPackage)
        return if (normalizedCurrent != null && normalizedCurrent in remainingPackages) {
            normalizedCurrent
        } else {
            remainingPackages.firstOrNull()
        }
    }

    private fun accessContext(appAllowlist: Set<String>, denylistedPackages: Set<String>): AccessContext =
        AccessContext(
            allowlist = appAllowlist.mapNotNull(::normalizePackage).toSet(),
            denylist = denylistedPackages.mapNotNull(::normalizePackage).toSet()
        )

    private fun normalizePackage(raw: String?): String? = raw
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }
}

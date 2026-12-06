package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.UiNode

object PolicyRules {
    val DEFAULT_DENYLISTED_PACKAGES: Set<String> = setOf(
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "com.lastpass.lpandroid",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "com.dashlane",
        "com.nordpass.android.app.password.manager",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",

        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.konylabs.capitalone",
        "com.monzo.android",
        "com.revolut.revolut",
        "com.starlingbank.android",
        "com.barclays.android.barclaysmobilebanking",
        "uk.co.hsbc.hsbcukmobilebanking",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.coinbase.android",
        "com.binance.dev",
        "com.droidkit.eval.bank"
    )

    val MESSAGING_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.whatsapp",
        "org.telegram.messenger",
        "com.slack",
        "com.discord",
        "com.google.android.gm",
        "com.facebook.orca",
        "com.snapchat.android",
        "org.thoughtcrime.securesms",
        "com.instagram.android"
    )

    val HARMLESS_SETTINGS: Set<String> = setOf(
        "global:window_animation_scale",
        "global:transition_animation_scale",
        "global:animator_duration_scale",
        "global:low_power",
        "global:stay_on_while_plugged_in",
        "system:screen_brightness",
        "system:screen_brightness_mode",
        "system:screen_off_timeout",
        "system:font_scale",
        "system:accelerometer_rotation",
        "system:haptic_feedback_enabled",
        "system:sound_effects_enabled"
    )

    private const val DROIDKIT_PACKAGE = "dev.droidkit.pocketharness"

    val PROTECTED_PACKAGES: Set<String> = setOf(
        "moe.shizuku.privileged.api",
        DROIDKIT_PACKAGE
    )

    private val PROTECTED_SETTING_KEYS = setOf(
        "adb_enabled",
        "adb_wifi_enabled",
        "development_settings_enabled",
        "enabled_accessibility_services",
        "accessibility_enabled",
        "install_non_market_apps",
        "device_provisioned"
    )

    private val PROTECTED_SETTING_FRAGMENTS = listOf(
        "accessibility",
        "adb",
        "developer",
        "development",
        "security"
    )

    private val PACKAGE_INSTALLER_PACKAGES = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.vending"
    )

    private val PERMISSION_CONTROLLER_PACKAGES = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    private const val SETTINGS_PACKAGE = "com.android.settings"
    private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val CLICK_EQUIVALENT_SWIPE_MAX_DISTANCE_PX = 48L

    val PROTECTED_NOTIFICATION_PUBLISHERS: Set<String> =
        PROTECTED_PACKAGES +
            PACKAGE_INSTALLER_PACKAGES +
            PERMISSION_CONTROLLER_PACKAGES +
            setOf(SETTINGS_PACKAGE, SYSTEM_UI_PACKAGE)

    private val ALLOWLIST_ENFORCED_TOOLS = setOf(
        "open_app",
        "list_virtual_displays",
        "create_virtual_display",
        "close_virtual_display",
        "tap",
        "long_press",
        "swipe",
        "type_text",
        "press_key",
        "act_on_notification"
    )

    private val AGENT_INPUT_TOOLS = setOf(
        "tap",
        "long_press",
        "swipe",
        "type_text",
        "press_key"
    )

    // Tools whose effect or output depends on whatever app is in the foreground of the target display.
    // Only these inherit the foreground package as a policy target; device-level tools (settings,
    // notifications, ghost display management, skills, SMS) must not be blocked just because, say,
    // DroidKit's own UI or a banking app happens to be on screen.
    private val FOREGROUND_UI_TOOLS = setOf(
        "tap",
        "long_press",
        "swipe",
        "type_text",
        "press_key",
        "read_screen",
        "screen_diff",
        "screenshot",
        "wait_for"
    )

    private val COMMIT_KEY_TOKENS = setOf(
        "ENTER",
        "KEYCODE_ENTER",
        "KEYEVENT_ENTER",
        "NUMPAD_ENTER",
        "KEYCODE_NUMPAD_ENTER",
        "KEYEVENT_NUMPAD_ENTER",
        "DPAD_CENTER",
        "KEYCODE_DPAD_CENTER",
        "KEYEVENT_DPAD_CENTER"
    )
    private val COMMIT_KEY_CODES = setOf(23, 66, 160)

    private val TAINT_SAFE_NAVIGATION_KEYS = setOf(
        "BACK",
        "KEYCODE_BACK",
        "HOME",
        "KEYCODE_HOME"
    )
    private val TAINT_SAFE_NAVIGATION_KEY_CODES = setOf(3, 4)

    private val TAINT_SAFE_READ_TOOLS = setOf(
        "read_screen",
        "screen_diff",
        "screenshot",
        "wait_for",
        "list_apps",
        "get_setting",
        "read_notifications",
        "list_ghost_displays",
        "list_displays",
        "list_skills",
        "session_info",
        "await_approval"
    )

    private val TAINTED_NAVIGATION_GESTURES = setOf("tap", "swipe")

    private val TAINTED_NAVIGATION_PHRASES = listOf(
        "back",
        "home",
        "close",
        "cancel",
        "previous",
        "navigate up"
    )

    private val SEND_LIKE_PHRASES = listOf(
        "send",
        "sms",
        "post",
        "submit",
        "reply",
        "deliver",
        "send_button",
        "send message button",
        "send_message_button"
    )

    private val INSTALL_PHRASES = listOf("install", "uninstall", "update", "remove")

    private val DELETION_PHRASES = listOf(
        "delete",
        "erase",
        "remove",
        "trash",
        "clear all",
        "permanently delete",
        "delete account"
    )

    private val PERMISSION_GRANT_PHRASES = listOf(
        "allow",
        "while using",
        "grant",
        "permit",
        "always allow"
    )

    private val SECURITY_ACCOUNT_PHRASES = listOf(
        "security",
        "account",
        "password",
        "lock",
        "biometric",
        "sign out",
        "signout",
        "screen lock",
        "fingerprint",
        "face unlock"
    )

    private val PAYMENT_PHRASES = listOf(
        "pay",
        "buy",
        "purchase",
        "checkout",
        "confirm payment",
        "place order",
        "transfer",
        "send money",
        "subscribe",
        "confirm & pay",
        "confirm and pay"
    )

    private val FACTORY_RESET_PHRASES = listOf(
        "masterclear",
        "master clear",
        "factory reset",
        "factory_reset",
        "erase all data",
        "reset phone",
        "wipe data",
        "recovery"
    )

    private val DEVELOPER_SETTINGS_PHRASES = listOf(
        "developmentsettings",
        "development settings",
        "developer options"
    )

    private val MATCH_SEPARATORS = Regex("[_\\-/&+]+")
    private val WHITESPACE = Regex("\\s+")
    private val NON_ALNUM = Regex("[^a-z0-9]")

    fun evaluate(
        request: ToolExecutionRequest,
        session: AgentSession,
        killSwitchActive: Boolean = false,
        denylistedPackages: Set<String> = DEFAULT_DENYLISTED_PACKAGES,
        approvalPending: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): PolicyEvaluation {
        val tool = normalizeTool(request.toolName)
        val primaryTargetPackage = primaryTargetPackage(request)
        val allTargetPackages = packageCandidates(request)

        if (killSwitchActive) {
            return hardDeny(
                RiskCategory.KILL_SWITCH_ACTIVE,
                "Kill switch is active; all agent actions are frozen",
                primaryTargetPackage
            )
        }

        when (session.status) {
            SessionStatus.KILLED -> return hardDeny(
                RiskCategory.KILL_SWITCH_ACTIVE,
                "Session ${session.sessionId} has been killed",
                primaryTargetPackage
            )
            SessionStatus.CLOSED -> return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Session ${session.sessionId} is closed",
                primaryTargetPackage
            )
            else -> Unit
        }

        if (nowMs - session.createdAtMs > session.maxDurationMs) {
            return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Time budget exhausted for session ${session.sessionId}",
                primaryTargetPackage
            )
        }

        val safeNavigationKey = tool == "press_key" &&
            keyTokenMatches(request, TAINT_SAFE_NAVIGATION_KEYS, TAINT_SAFE_NAVIGATION_KEY_CODES)
        val blocksAgentInput = tool in AGENT_INPUT_TOOLS && !safeNavigationKey
        val protectedPackage = allTargetPackages.firstOrNull {
            it in PROTECTED_PACKAGES ||
                (approvalPending && blocksAgentInput && it == SYSTEM_UI_PACKAGE) ||
                (tool == "act_on_notification" && it in PROTECTED_NOTIFICATION_PUBLISHERS)
        }
        if (protectedPackage != null && !(protectedPackage == DROIDKIT_PACKAGE && safeNavigationKey)) {
            val reason = if (protectedPackage == SYSTEM_UI_PACKAGE && approvalPending && blocksAgentInput) {
                "Agent input targeting System UI is forbidden while an approval is pending"
            } else {
                "Actions targeting protected system component $protectedPackage are forbidden"
            }
            return hardDeny(
                RiskCategory.PROTECTED_SYSTEM,
                reason,
                protectedPackage
            )
        }

        if (isProtectedSettingsMutation(request, tool) || mentionsAny(requestEvidence(request), DEVELOPER_SETTINGS_PHRASES)) {
            return hardDeny(
                RiskCategory.PROTECTED_SYSTEM,
                "Developer, ADB, security, and accessibility control-plane changes are forbidden",
                primaryTargetPackage
            )
        }

        if (mentionsAny(requestEvidence(request), FACTORY_RESET_PHRASES)) {
            return hardDeny(
                RiskCategory.FACTORY_RESET,
                "Factory reset, wipe, and recovery actions are forbidden",
                primaryTargetPackage
            )
        }

        val normalizedDenylist = denylistedPackages.mapNotNull { normalizePackage(it) }.toSet()
        val deniedPackage = allTargetPackages.firstOrNull { it in normalizedDenylist }
        if (deniedPackage != null) {
            return hardDeny(
                RiskCategory.DENYLISTED_APP,
                "Actions targeting denylisted application $deniedPackage are forbidden",
                deniedPackage
            )
        }

        if (session.appAllowlist.isNotEmpty() && tool in ALLOWLIST_ENFORCED_TOOLS) {
            val normalizedAllowlist = session.appAllowlist.mapNotNull { normalizePackage(it) }.toSet()
            val explicitPackage = explicitPackageArg(request)
            val activePackage = normalizePackage(request.activePackage)
            val candidateTargets = when (tool) {
                "open_app" -> listOfNotNull(explicitPackage ?: activePackage)
                "act_on_notification" -> listOfNotNull(
                    explicitPackage,
                    normalizePackage(request.notificationPublisher),
                    normalizePackage(request.notificationOpPublisher)
                ).distinct()
                else -> listOfNotNull(
                    explicitPackage,
                    activePackage,
                    normalizePackage(request.targetNode?.pkg),
                    normalizePackage(clickEquivalentSwipeEndNode(request)?.pkg)
                ).distinct()
            }
            val violatingTarget = candidateTargets.firstOrNull { it !in normalizedAllowlist }
            if (violatingTarget != null) {
                return hardDeny(
                    RiskCategory.ALLOWLIST_VIOLATION,
                    "Package $violatingTarget is outside this session's app allowlist",
                    violatingTarget
                )
            }
        }

        if (session.taintedByInjection && !isTaintedCapabilityAllowed(request, tool, session)) {
            return hardDeny(
                RiskCategory.PROMPT_INJECTION,
                "Session is tainted by suspected prompt injection; only read-only and non-outbound navigation actions are allowed",
                primaryTargetPackage
            )
        }

        if (session.status == SessionStatus.BUDGET_EXCEEDED) {
            return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Session ${session.sessionId} has already exhausted its budget",
                primaryTargetPackage
            )
        }
        if (session.stepsUsed >= session.maxSteps) {
            return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Step budget exhausted (${session.stepsUsed}/${session.maxSteps})",
                primaryTargetPackage
            )
        }

        committingInputRiskCategory(request, tool)?.let { category ->
            return requiresApproval(
                category,
                "Input that can submit or commit the focused control requires explicit on-device approval",
                primaryTargetPackage,
                "Approve a potentially submitting input action?"
            )
        }

        if (requiresMessagingApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.MESSAGING,
                "Sending or replying to a message requires explicit on-device approval",
                primaryTargetPackage,
                "Approve sending or replying to a message?"
            )
        }

        if (requiresUnknownNotificationActionApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.SECURITY_ACCOUNT,
                "Notification action buttons can trigger arbitrary effects in the publishing app and require explicit on-device approval",
                primaryTargetPackage,
                "Approve a notification action with an unknown effect?"
            )
        }

        if (requiresInstallApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.INSTALL_UNINSTALL,
                "Installing, updating, or removing an app requires explicit on-device approval",
                primaryTargetPackage,
                "Approve an app install, update, or removal?"
            )
        }

        if (requiresDeletionApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.DELETION,
                "Deleting or erasing data requires explicit on-device approval",
                primaryTargetPackage,
                "Approve a destructive deletion action?"
            )
        }

        if (requiresPermissionApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.PERMISSION_GRANT,
                "Granting an Android permission requires explicit on-device approval",
                primaryTargetPackage,
                "Approve granting a permission?"
            )
        }

        if (requiresSecurityOrAccountApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.SECURITY_ACCOUNT,
                "Security, account, lock, or sign-out changes require explicit on-device approval",
                primaryTargetPackage,
                "Approve a security or account settings change?"
            )
        }

        if (requiresPaymentApproval(request, tool)) {
            return requiresApproval(
                RiskCategory.PAYMENT,
                "Payment, purchase, transfer, or subscription actions require explicit on-device approval",
                primaryTargetPackage,
                "Approve a payment or purchase action?"
            )
        }

        return PolicyEvaluation(
            decision = PolicyDecision.ALLOW,
            category = RiskCategory.NONE,
            reason = "Low-risk action allowed by default policy",
            targetPackage = primaryTargetPackage
        )
    }

    private fun requiresMessagingApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (tool == "send_sms" || tool == "send_message") return true
        if (tool == "act_on_notification" &&
            (isReplyAction(request) || request.notificationActionHasRemoteInput == true)
        ) {
            return true
        }
        return isSendNodeInteraction(request, tool) && !isClearlyPaymentInteraction(request)
    }

    private fun requiresUnknownNotificationActionApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (tool != "act_on_notification") return false
        return argValue(request, "action")?.trim()?.lowercase() == "action"
    }

    private fun isTaintedCapabilityAllowed(
        request: ToolExecutionRequest,
        tool: String,
        session: AgentSession
    ): Boolean {
        if (tool in TAINT_SAFE_READ_TOOLS) return true
        if (tool == "press_key" && keyTokenMatches(request, TAINT_SAFE_NAVIGATION_KEYS, TAINT_SAFE_NAVIGATION_KEY_CODES)) return true
        if (tool == "act_on_notification" && argValue(request, "action")?.trim()?.lowercase() == "dismiss") return true
        return false
    }

    private fun isTaintedOpenAppAllowed(request: ToolExecutionRequest, session: AgentSession): Boolean {
        val targetPackage = explicitPackageArg(request) ?: return false
        val normalizedAllowlist = session.appAllowlist.mapNotNull { normalizePackage(it) }.toSet()
        val activePackage = normalizePackage(request.activePackage)
        return targetPackage in normalizedAllowlist || (activePackage != null && targetPackage == activePackage)
    }

    private fun isTaintedNavigationGestureAllowed(request: ToolExecutionRequest, session: AgentSession): Boolean {
        val normalizedAllowlist = session.appAllowlist.mapNotNull { normalizePackage(it) }.toSet()
        if (normalizedAllowlist.isEmpty()) return false
        val activePackage = normalizePackage(request.activePackage) ?: return false
        if (activePackage !in normalizedAllowlist) return false

        val explicitPackage = explicitPackageArg(request)
        if (explicitPackage != null && explicitPackage !in normalizedAllowlist) return false
        val nodePackage = normalizePackage(request.targetNode?.pkg)
        if (nodePackage != null && nodePackage !in normalizedAllowlist) return false
        return when (normalizeTool(request.toolName)) {
            "swipe" -> true
            "tap" -> mentionsAny(taintedNavigationDescriptorFields(request), TAINTED_NAVIGATION_PHRASES)
            else -> false
        }
    }

    private fun taintedNavigationDescriptorFields(request: ToolExecutionRequest): List<String> =
        request.targetNode?.let { navigationNodeFieldsRecursively(it) }?.filter { it.isNotBlank() } ?: emptyList()

    private fun navigationNodeFieldsRecursively(node: UiNode, depth: Int = 0): List<String> = buildList {
        node.resourceId?.let { add(it) }
        node.text?.let { add(it) }
        node.desc?.let { add(it) }
        if (depth < 6) {
            node.children.forEach { child -> addAll(navigationNodeFieldsRecursively(child, depth + 1)) }
        }
    }

    private fun requiresAnyApproval(request: ToolExecutionRequest, tool: String): Boolean =
        committingInputRiskCategory(request, tool) != null ||
            requiresMessagingApproval(request, tool) ||
            requiresInstallApproval(request, tool) ||
            requiresDeletionApproval(request, tool) ||
            requiresPermissionApproval(request, tool) ||
            requiresSecurityOrAccountApproval(request, tool) ||
            requiresPaymentApproval(request, tool)

    private fun committingInputRiskCategory(request: ToolExecutionRequest, tool: String): RiskCategory? {
        if (!isPotentiallyCommittingInput(request, tool)) return null
        if (isPositivelyIdentifiedNavigationInput(request)) return null
        return inferCommitRiskCategory(request)
    }

    private fun isPotentiallyCommittingInput(request: ToolExecutionRequest, tool: String): Boolean = when {
        tool == "type_text" -> argValue(request, "text", "value", "input").orEmpty().any { it == '\n' || it == '\r' }
        tool == "press_key" -> keyTokenMatches(request, COMMIT_KEY_TOKENS, COMMIT_KEY_CODES)
        else -> false
    }

    private val NAVIGATION_INPUT_TOKEN = Regex("search|query|url|address bar|addressbar|omnibox|location bar|navigation")

    private fun isPositivelyIdentifiedNavigationInput(request: ToolExecutionRequest): Boolean {
        val node = request.targetNode ?: return false
        if (!node.focused) return false
        val nodePackage = normalizePackage(node.pkg) ?: return false
        val activePackage = normalizePackage(request.activePackage)
        if (activePackage != null && activePackage != nodePackage) return false
        val inputLike = node.editable ||
            node.role.contains("text_field", ignoreCase = true) ||
            node.role.contains("webview", ignoreCase = true) ||
            "set_text" in node.actions
        if (!inputLike) return false
        return listOfNotNull(node.resourceId, node.text, node.desc).any { raw ->
            val normalized = raw.lowercase().replace(MATCH_SEPARATORS, " ").replace(WHITESPACE, " ")
            NAVIGATION_INPUT_TOKEN.containsMatchIn(normalized)
        }
    }

    private fun isSensitiveCommitContext(request: ToolExecutionRequest): Boolean {
        val packages = packageCandidates(request)
        if (packages.any {
                it in MESSAGING_PACKAGES ||
                    it == WALLET_PACKAGE ||
                    it in PACKAGE_INSTALLER_PACKAGES ||
                    it in PERMISSION_CONTROLLER_PACKAGES ||
                    it == SETTINGS_PACKAGE
            }
        ) return true
        val descriptors = targetDescriptorFields(request)
        return mentionsAny(descriptors, SEND_LIKE_PHRASES) ||
            mentionsAny(descriptors, INSTALL_PHRASES) ||
            mentionsAny(descriptors, DELETION_PHRASES) ||
            mentionsAny(descriptors, PERMISSION_GRANT_PHRASES) ||
            mentionsAny(descriptors, SECURITY_ACCOUNT_PHRASES) ||
            mentionsAny(descriptors, PAYMENT_PHRASES)
    }

    private fun inferCommitRiskCategory(request: ToolExecutionRequest): RiskCategory {
        val packages = packageCandidates(request)
        val descriptors = targetDescriptorFields(request)
        return when {
            packages.any { it == WALLET_PACKAGE } || mentionsAny(descriptors, PAYMENT_PHRASES) ->
                RiskCategory.PAYMENT
            packages.any { it in PACKAGE_INSTALLER_PACKAGES } || mentionsAny(descriptors, INSTALL_PHRASES) ->
                RiskCategory.INSTALL_UNINSTALL
            packages.any { it in PERMISSION_CONTROLLER_PACKAGES } || mentionsAny(descriptors, PERMISSION_GRANT_PHRASES) ->
                RiskCategory.PERMISSION_GRANT
            packages.any { it == SETTINGS_PACKAGE } || mentionsAny(descriptors, SECURITY_ACCOUNT_PHRASES) ->
                RiskCategory.SECURITY_ACCOUNT
            mentionsAny(descriptors, DELETION_PHRASES) ->
                RiskCategory.DELETION
            else -> RiskCategory.MESSAGING
        }
    }

    private fun requiresInstallApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it in PACKAGE_INSTALLER_PACKAGES }) return false
        return mentionsAny(targetDescriptorFields(request), INSTALL_PHRASES)
    }

    private fun requiresDeletionApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (tool == "swipe" && isPotentialSwipeToDelete(request)) return true
        if (!isTapOrEnterInteraction(request, tool)) return false
        return mentionsAny(targetDescriptorFields(request), DELETION_PHRASES)
    }

    private fun isPotentialSwipeToDelete(request: ToolExecutionRequest): Boolean {
        val x1 = argValue(request, "x1")?.toIntOrNull() ?: return false
        val x2 = argValue(request, "x2")?.toIntOrNull() ?: return false
        val y1 = argValue(request, "y1")?.toIntOrNull() ?: return false
        val y2 = argValue(request, "y2")?.toIntOrNull() ?: return false
        val horizontalDistance = kotlin.math.abs(x2 - x1)
        if (horizontalDistance == 0 || horizontalDistance < kotlin.math.abs(y2 - y1)) return false
        if (packageCandidates(request).none(::isMailMessagingOrFilePackage)) return false
        return request.targetNode?.let(::hasListItemEvidence) == true
    }

    private fun isMailMessagingOrFilePackage(packageName: String): Boolean {
        if (packageName in MESSAGING_PACKAGES) return true
        return packageName.contains("mail") ||
            packageName.contains("messag") ||
            packageName.contains("file") ||
            packageName.contains("documentsui") ||
            packageName.contains("explorer")
    }

    private fun hasListItemEvidence(node: UiNode): Boolean {
        if (node.role.contains("list", ignoreCase = true)) return true
        val descriptor = listOfNotNull(node.resourceId, node.desc, node.text)
            .joinToString(" ")
            .lowercase()
            .replace(MATCH_SEPARATORS, " ")
        return listOf("list item", "listitem", "row", "conversation", "thread", "message item", "file item")
            .any { it in descriptor } ||
            node.children.any(::hasListItemEvidence)
    }

    private fun requiresPermissionApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it in PERMISSION_CONTROLLER_PACKAGES }) return false
        return mentionsAny(targetDescriptorFields(request), PERMISSION_GRANT_PHRASES)
    }

    private fun requiresSecurityOrAccountApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (isSetSettingTool(tool)) {
            val namespace = normalizeSettingKey(argValue(request, "namespace", "type"))
            val key = normalizeSettingKey(argValue(request, "key", "setting", "name"))
            if (!isHarmlessSetting(namespace, key)) return true
        }

        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it == SETTINGS_PACKAGE }) return false
        return mentionsAny(targetDescriptorFields(request), SECURITY_ACCOUNT_PHRASES)
    }

    private fun isHarmlessSetting(namespace: String?, key: String?): Boolean =
        namespace != null && key != null && "$namespace:$key" in HARMLESS_SETTINGS

    private fun requiresPaymentApproval(request: ToolExecutionRequest, tool: String): Boolean {
        val packages = packageCandidates(request)
        val interactiveTool = tool in setOf("open_app", "tap", "long_press", "swipe", "type_text", "press_key")
        if (interactiveTool && packages.any { it == WALLET_PACKAGE }) return true
        if (!isTapOrEnterInteraction(request, tool)) return false
        return mentionsAny(targetDescriptorFields(request), PAYMENT_PHRASES)
    }

    private fun isClearlyPaymentInteraction(request: ToolExecutionRequest): Boolean =
        packageCandidates(request).any { it == WALLET_PACKAGE } ||
            mentionsAny(targetDescriptorFields(request), PAYMENT_PHRASES)

    private fun isProtectedSettingsMutation(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isSetSettingTool(tool)) return false
        val keys = listOfNotNull(
            argValue(request, "key", "setting", "name")
        )
        return keys.any { key -> isProtectedSettingKey(key) }
    }

    private fun isProtectedSettingKey(key: String): Boolean {
        val normalized = normalizeSettingKey(key) ?: return false
        return normalized in PROTECTED_SETTING_KEYS ||
            PROTECTED_SETTING_FRAGMENTS.any { fragment -> normalized.contains(fragment) }
    }

    private fun isSetSettingTool(tool: String): Boolean = tool == "set_setting" || tool == "setsetting"

    private fun isSendNodeInteraction(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        return mentionsAny(targetDescriptorFields(request), SEND_LIKE_PHRASES)
    }

    private fun isTapOrEnterInteraction(request: ToolExecutionRequest, tool: String): Boolean {
        if (tool == "tap" || tool == "click" || tool == "double_tap" || tool == "double_click") return true
        if (tool == "long_press" || tool == "long_click") return true
        if (tool == "swipe" && isClickEquivalentSwipe(request)) return true
        if (tool == "type_text") {
            return argValue(request, "text", "value", "input").orEmpty().any { it == '\n' || it == '\r' }
        }
        if (tool != "press_key") return false
        return keyTokenMatches(request, COMMIT_KEY_TOKENS, COMMIT_KEY_CODES)
    }

    fun isClickEquivalentSwipe(request: ToolExecutionRequest): Boolean {
        if (normalizeTool(request.toolName) != "swipe") return false
        val x1 = argValue(request, "x1")?.toIntOrNull() ?: return false
        val y1 = argValue(request, "y1")?.toIntOrNull() ?: return false
        val x2 = argValue(request, "x2")?.toIntOrNull() ?: return false
        val y2 = argValue(request, "y2")?.toIntOrNull() ?: return false
        val dx = x2.toLong() - x1.toLong()
        val dy = y2.toLong() - y1.toLong()
        val maxDistance = CLICK_EQUIVALENT_SWIPE_MAX_DISTANCE_PX
        return dx * dx + dy * dy <= maxDistance * maxDistance
    }

    private fun clickEquivalentSwipeEndNode(request: ToolExecutionRequest): UiNode? =
        if (isClickEquivalentSwipe(request)) request.swipeEndTargetNode else null

    private fun normalizedKeyToken(request: ToolExecutionRequest): String? =
        argValue(request, "key", "keyCode", "key_name")?.trim()?.uppercase()

    private fun keyTokenMatches(
        request: ToolExecutionRequest,
        names: Set<String>,
        keyCodes: Set<Int>
    ): Boolean {
        val token = normalizedKeyToken(request) ?: return false
        val numericKeyCode = token.toIntOrNull()
        return token in names || (numericKeyCode != null && numericKeyCode in keyCodes)
    }

    private fun isReplyAction(request: ToolExecutionRequest): Boolean {
        val action = argValue(request, "action")?.trim()?.lowercase()
        val replyText = argValue(request, "replyText", "reply", "text")
        return action == "reply" || (action == null && !replyText.isNullOrBlank())
    }

    fun isProtectedNotificationPublisher(packageName: String?): Boolean =
        normalizePackage(packageName)?.let { it in PROTECTED_NOTIFICATION_PUBLISHERS } == true

    fun isDefaultDenylistedPackage(packageName: String?): Boolean =
        normalizePackage(packageName)?.let { it in DEFAULT_DENYLISTED_PACKAGES } == true
    private fun primaryTargetPackage(request: ToolExecutionRequest): String? =
        explicitPackageArg(request)
            ?: normalizePackage(request.notificationPublisher)
            ?: foregroundTargetPackage(request)

    private fun foregroundTargetPackage(request: ToolExecutionRequest): String? =
        if (normalizeTool(request.toolName) in FOREGROUND_UI_TOOLS) normalizePackage(request.activePackage) else null

    private fun explicitPackageArg(request: ToolExecutionRequest): String? =
        normalizePackage(argValue(request, "packageName", "package", "pkg"))

    private fun packageCandidates(request: ToolExecutionRequest): List<String> = listOfNotNull(
        explicitPackageArg(request),
        normalizePackage(request.notificationPublisher),
        normalizePackage(request.notificationOpPublisher),
        foregroundTargetPackage(request),
        normalizePackage(request.targetNode?.pkg),
        normalizePackage(clickEquivalentSwipeEndNode(request)?.pkg)
    ).distinct()

    private fun argValue(request: ToolExecutionRequest, vararg names: String): String? {
        names.forEach { name ->
            val normalizedName = normalizeArgName(name)
            request.args.entries.firstOrNull { normalizeArgName(it.key) == normalizedName }?.let { return it.value }
        }
        return null
    }

    private fun normalizeArgName(raw: String): String = raw.lowercase().replace("_", "")

    private fun normalizeTool(raw: String): String = raw.trim().lowercase()

    private fun normalizePackage(raw: String?): String? = raw
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }

    private fun normalizeSettingKey(raw: String?): String? = raw
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }

    private fun requestEvidence(request: ToolExecutionRequest): List<String> = buildList {
        add(request.toolName)
        addAll(request.args.keys)
        addAll(request.args.values)
        request.activePackage?.let { add(it) }
        request.targetNode?.let { addAll(nodeFieldsRecursively(it)) }
        clickEquivalentSwipeEndNode(request)?.let { addAll(nodeFieldsRecursively(it)) }
    }

    private fun targetDescriptorFields(request: ToolExecutionRequest): List<String> = buildList {
        request.targetNode?.let { addAll(nodeFieldsRecursively(it)) }
        clickEquivalentSwipeEndNode(request)?.let { addAll(nodeFieldsRecursively(it)) }
        listOfNotNull(
            argValue(request, "text", "label"),
            argValue(request, "desc", "contentDesc", "content_description"),
            argValue(request, "resourceId", "resource_id", "id")
        ).forEach { add(it) }
    }.filter { it.isNotBlank() }

    private fun nodeFieldsRecursively(node: UiNode, depth: Int = 0): List<String> = buildList {
        node.resourceId?.let { add(it) }
        node.text?.let { add(it) }
        node.desc?.let { add(it) }
        node.pkg?.let { add(it) }
        if (depth < 6) {
            node.children.forEach { child -> addAll(nodeFieldsRecursively(child, depth + 1)) }
        }
    }

    private fun mentionsAny(texts: List<String>, phrases: List<String>): Boolean {
        if (texts.isEmpty()) return false
        return texts.any { text -> phrases.any { phrase -> containsPhrase(text, phrase) } }
    }

    private fun containsPhrase(text: String, phrase: String): Boolean {
        val normalizedText = normalizeForMatch(text)
        val normalizedPhrase = normalizeForMatch(phrase)
        val compactText = compactForMatch(normalizedText)
        val compactPhrase = compactForMatch(normalizedPhrase)
        return normalizedText.contains(normalizedPhrase) ||
            (compactPhrase.isNotEmpty() && compactText.contains(compactPhrase))
    }

    private fun normalizeForMatch(raw: String): String = raw
        .lowercase()
        .replace(MATCH_SEPARATORS, " ")
        .replace(WHITESPACE, " ")
        .trim()

    private fun compactForMatch(raw: String): String = raw.replace(NON_ALNUM, "")

    private fun hardDeny(category: RiskCategory, reason: String, targetPackage: String?): PolicyEvaluation =
        PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = category,
            reason = reason,
            targetPackage = targetPackage
        )

    private fun requiresApproval(
        category: RiskCategory,
        reason: String,
        targetPackage: String?,
        userSummary: String
    ): PolicyEvaluation = PolicyEvaluation(
        decision = PolicyDecision.REQUIRE_APPROVAL,
        category = category,
        reason = reason,
        targetPackage = targetPackage,
        requiresUserSummary = userSummary
    )
}

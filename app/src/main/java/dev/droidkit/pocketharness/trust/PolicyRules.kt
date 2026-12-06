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
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale",
        "low_power",
        "screen_brightness",
        "screen_brightness_mode",
        "screen_off_timeout",
        "font_scale",
        "accelerometer_rotation",
        "haptic_feedback_enabled",
        "sound_effects_enabled",
        "airplane_mode_on",
        "stay_on_while_plugged_in"
    )

    val PROTECTED_PACKAGES: Set<String> = setOf(
        "moe.shizuku.privileged.api",
        "dev.droidkit.pocketharness"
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

    private val VERIFICATION_WORDS = Regex(
        "(?i)\\b(?:2fa|otp|one[-\\s]?time(?:\\s+pass)?code|verification\\s+code|security\\s+code|passcode|password)\\b"
    )
    private val STANDALONE_OTP = Regex("\\b\\d{4,8}\\b")
    private val MATCH_SEPARATORS = Regex("[_\\-/&+]+")
    private val WHITESPACE = Regex("\\s+")
    private val NON_ALNUM = Regex("[^a-z0-9]")

    fun evaluate(
        request: ToolExecutionRequest,
        session: AgentSession,
        killSwitchActive: Boolean = false,
        denylistedPackages: Set<String> = DEFAULT_DENYLISTED_PACKAGES,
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
            SessionStatus.BUDGET_EXCEEDED -> return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Session ${session.sessionId} has already exhausted its budget",
                primaryTargetPackage
            )
            else -> Unit
        }

        if (session.stepsUsed >= session.maxSteps) {
            return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Step budget exhausted (${session.stepsUsed}/${session.maxSteps})",
                primaryTargetPackage
            )
        }
        if (nowMs - session.createdAtMs > session.maxDurationMs) {
            return hardDeny(
                RiskCategory.BUDGET_EXCEEDED,
                "Time budget exhausted for session ${session.sessionId}",
                primaryTargetPackage
            )
        }

        val protectedPackage = allTargetPackages.firstOrNull {
            it in PROTECTED_PACKAGES ||
                (tool == "act_on_notification" && it in PROTECTED_NOTIFICATION_PUBLISHERS)
        }
        if (protectedPackage != null) {
            return hardDeny(
                RiskCategory.PROTECTED_SYSTEM,
                "Actions targeting protected system component $protectedPackage are forbidden",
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
                    normalizePackage(request.targetNode?.pkg)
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

        if (session.taintedByInjection && isTaintedMessagingAttempt(request, tool)) {
            return hardDeny(
                RiskCategory.PROMPT_INJECTION,
                "Session is tainted by suspected prompt injection; outbound messaging is blocked",
                primaryTargetPackage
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

    private fun isTaintedMessagingAttempt(request: ToolExecutionRequest, tool: String): Boolean {
        if (requiresMessagingApproval(request, tool) || isSendNodeInteraction(request, tool)) return true
        val packages = packageCandidates(request)
        if (tool == "open_app" && packages.any { it in MESSAGING_PACKAGES }) return true
        if (tool == "type_text") {
            if (packages.any { it in MESSAGING_PACKAGES }) return true
            val typedText = argValue(request, "text", "value", "input").orEmpty()
            if (containsVerificationMaterial(typedText)) return true
        }
        return false
    }

    private fun requiresInstallApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it in PACKAGE_INSTALLER_PACKAGES }) return false
        return mentionsAny(targetDescriptorFields(request), INSTALL_PHRASES)
    }

    private fun requiresDeletionApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        return mentionsAny(targetDescriptorFields(request), DELETION_PHRASES)
    }

    private fun requiresPermissionApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it in PERMISSION_CONTROLLER_PACKAGES }) return false
        return mentionsAny(targetDescriptorFields(request), PERMISSION_GRANT_PHRASES)
    }

    private fun requiresSecurityOrAccountApproval(request: ToolExecutionRequest, tool: String): Boolean {
        if (isSetSettingTool(tool)) {
            val namespace = argValue(request, "namespace", "type")?.trim()?.lowercase()
            if (namespace == "secure") {
                val key = normalizeSettingKey(argValue(request, "key", "setting", "name"))
                if (key == null || key !in HARMLESS_SETTINGS) return true
            }
        }

        if (!isTapOrEnterInteraction(request, tool)) return false
        if (packageCandidates(request).none { it == SETTINGS_PACKAGE }) return false
        return mentionsAny(targetDescriptorFields(request), SECURITY_ACCOUNT_PHRASES)
    }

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
        if (tool == "tap" || tool == "click") return true
        if (tool != "press_key") return false
        val keyValues = request.args.values.map { it.trim().lowercase() }
        return keyValues.any { value ->
            value == "enter" ||
                value == "keyevent_enter" ||
                value == "keycode_enter" ||
                value == "numpad_enter" ||
                value == "66"
        }
    }

    private fun isReplyAction(request: ToolExecutionRequest): Boolean {
        val action = argValue(request, "action")?.trim()?.lowercase()
        val replyText = argValue(request, "replyText", "reply", "text")
        return action == "reply" || (action == null && !replyText.isNullOrBlank())
    }

    private fun containsVerificationMaterial(text: String): Boolean {
        if (text.isBlank()) return false
        return VERIFICATION_WORDS.containsMatchIn(text) || STANDALONE_OTP.containsMatchIn(text)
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
        normalizePackage(argValue(request, "package", "packageName", "pkg"))

    private fun packageCandidates(request: ToolExecutionRequest): List<String> = listOfNotNull(
        explicitPackageArg(request),
        normalizePackage(request.notificationPublisher),
        normalizePackage(request.notificationOpPublisher),
        foregroundTargetPackage(request),
        normalizePackage(request.targetNode?.pkg)
    ).distinct()

    private fun argValue(request: ToolExecutionRequest, vararg names: String): String? {
        val wanted = names.map { normalizeArgName(it) }.toSet()
        return request.args.entries.firstOrNull { normalizeArgName(it.key) in wanted }?.value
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
    }

    private fun targetDescriptorFields(request: ToolExecutionRequest): List<String> = buildList {
        request.targetNode?.let { addAll(nodeFieldsRecursively(it)) }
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

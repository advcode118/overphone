package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import org.junit.Assert.assertEquals
import org.junit.Test

class PolicyEngineTest {
    @Test
    fun `read-only tools are allowed by default`() {
        val evaluation = evaluate(request("read_screen", activePackage = "com.example.app"))

        assertEquals(PolicyDecision.ALLOW, evaluation.decision)
        assertEquals(RiskCategory.NONE, evaluation.category)
        assertEquals("com.example.app", evaluation.targetPackage)
    }

    @Test
    fun `foreground package only constrains foreground ui tools`() {
        val setting = evaluate(
            request("set_setting", activePackage = "dev.droidkit.pocketharness",
                args = mapOf("namespace" to "global", "key" to "window_animation_scale", "value" to "0.5"))
        )
        assertEquals(PolicyDecision.ALLOW, setting.decision)

        val notifications = evaluate(request("read_notifications", activePackage = "dev.droidkit.pocketharness"))
        assertEquals(PolicyDecision.ALLOW, notifications.decision)

        val tapOnSelf = evaluate(request("tap", activePackage = "dev.droidkit.pocketharness"))
        assertEquals(PolicyDecision.HARD_DENY, tapOnSelf.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, tapOnSelf.category)

        val readBank = evaluate(request("read_screen", activePackage = "com.chase.sig.android"))
        assertEquals(PolicyDecision.HARD_DENY, readBank.decision)
    }

    @Test
    fun `agent input targeting droidkit itself is hard denied`() {
        listOf("tap", "long_press", "swipe", "type_text", "press_key").forEach { tool ->
            val args = if (tool == "press_key") mapOf("key" to "ENTER") else emptyMap()
            val evaluation = evaluate(
                request(tool, args = args, activePackage = "dev.droidkit.pocketharness")
            )
            assertEquals(tool, PolicyDecision.HARD_DENY, evaluation.decision)
            assertEquals(tool, RiskCategory.PROTECTED_SYSTEM, evaluation.category)
        }

        val targetNodeInSelf = evaluate(
            request(
                "tap",
                activePackage = "com.example.other",
                targetNode = node(text = "Approve", pkg = "dev.droidkit.pocketharness")
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, targetNodeInSelf.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, targetNodeInSelf.category)
    }

    @Test
    fun `open app targeting droidkit itself is hard denied`() {
        val evaluation = evaluate(
            request("open_app", args = mapOf("packageName" to "dev.droidkit.pocketharness"))
        )

        assertEquals(PolicyDecision.HARD_DENY, evaluation.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, evaluation.category)
    }

    @Test
    fun `system ui input is hard denied while approval is pending`() {
        listOf("tap", "long_press", "swipe", "type_text", "press_key").forEach { tool ->
            val args = if (tool == "press_key") mapOf("key" to "ENTER") else emptyMap()
            val evaluation = evaluate(
                request(tool, args = args, activePackage = "com.android.systemui"),
                approvalPending = true
            )
            assertEquals(tool, PolicyDecision.HARD_DENY, evaluation.decision)
            assertEquals(tool, RiskCategory.PROTECTED_SYSTEM, evaluation.category)
        }

        val targetedShadeNode = evaluate(
            request(
                "tap",
                activePackage = "com.example.other",
                targetNode = node(text = "Approve", pkg = "com.android.systemui")
            ),
            approvalPending = true
        )
        assertEquals(PolicyDecision.HARD_DENY, targetedShadeNode.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, targetedShadeNode.category)

        val noPendingApproval = evaluate(request("tap", activePackage = "com.android.systemui"))
        assertEquals(PolicyDecision.ALLOW, noPendingApproval.decision)

        val backWhilePending = evaluate(
            request("press_key", args = mapOf("key" to "BACK"), activePackage = "com.android.systemui"),
            approvalPending = true
        )
        assertEquals(PolicyDecision.ALLOW, backWhilePending.decision)
    }

    @Test
    fun `kill switch overrides every other rule`() {
        val evaluation = evaluate(
            request("read_screen", activePackage = "com.example.app"),
            killSwitchActive = true
        )

        assertEquals(PolicyDecision.HARD_DENY, evaluation.decision)
        assertEquals(RiskCategory.KILL_SWITCH_ACTIVE, evaluation.category)
    }

    @Test
    fun `terminal sessions and exhausted budgets are hard denied`() {
        val killed = evaluate(request("read_screen"), session(status = SessionStatus.KILLED))
        assertEquals(PolicyDecision.HARD_DENY, killed.decision)
        assertEquals(RiskCategory.KILL_SWITCH_ACTIVE, killed.category)

        val closed = evaluate(request("read_screen"), session(status = SessionStatus.CLOSED))
        assertEquals(PolicyDecision.HARD_DENY, closed.decision)

        val stepBudget = evaluate(request("tap"), session(stepsUsed = 10, maxSteps = 10))
        assertEquals(PolicyDecision.HARD_DENY, stepBudget.decision)
        assertEquals(RiskCategory.BUDGET_EXCEEDED, stepBudget.category)

        val timeBudget = evaluate(
            request("tap"),
            session(createdAtMs = 100L, maxDurationMs = 500L),
            nowMs = 601L
        )
        assertEquals(PolicyDecision.HARD_DENY, timeBudget.decision)
        assertEquals(RiskCategory.BUDGET_EXCEEDED, timeBudget.category)
    }

    @Test
    fun `protected system targets and control-plane settings are hard denied`() {
        val shizuku = evaluate(request("open_app", args = mapOf("package" to "moe.shizuku.privileged.api")))
        assertEquals(PolicyDecision.HARD_DENY, shizuku.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, shizuku.category)

        val self = evaluate(request("read_screen", activePackage = "dev.droidkit.pocketharness"))
        assertEquals(PolicyDecision.HARD_DENY, self.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, self.category)

        val adb = evaluate(
            request(
                "set_setting",
                args = mapOf("namespace" to "secure", "key" to "adb_enabled", "value" to "1")
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, adb.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, adb.category)

        val accessibility = evaluate(
            request(
                "set_setting",
                args = mapOf(
                    "namespace" to "secure",
                    "key" to "enabled_accessibility_services",
                    "value" to "evil"
                )
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, accessibility.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, accessibility.category)

        val developerOptions = evaluate(
            request(
                "open_app",
                args = mapOf(
                    "package" to "com.android.settings",
                    "activity" to "com.android.settings.DevelopmentSettings"
                )
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, developerOptions.decision)
        assertEquals(RiskCategory.PROTECTED_SYSTEM, developerOptions.category)
    }

    @Test
    fun `factory reset and recovery evidence is hard denied`() {
        val masterClear = evaluate(
            request(
                "open_app",
                args = mapOf(
                    "package" to "com.android.settings",
                    "activity" to "com.android.settings.MasterClear"
                )
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, masterClear.decision)
        assertEquals(RiskCategory.FACTORY_RESET, masterClear.category)

        val wipeText = evaluate(
            request(
                "tap",
                activePackage = "com.android.settings",
                targetNode = node(text = "Erase all data", pkg = "com.android.settings")
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, wipeText.decision)
        assertEquals(RiskCategory.FACTORY_RESET, wipeText.category)
    }

    @Test
    fun `banking and password manager denylist applies even to reads`() {
        val bankingRead = evaluate(request("read_screen", activePackage = "com.chase.sig.android"))
        assertEquals(PolicyDecision.HARD_DENY, bankingRead.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, bankingRead.category)

        val passwordManagerNode = evaluate(
            request(
                "screenshot",
                targetNode = node(pkg = "com.x8bit.bitwarden")
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, passwordManagerNode.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, passwordManagerNode.category)

        val evalBank = evaluate(request("open_app", args = mapOf("package" to "com.droidkit.eval.bank")))
        assertEquals(PolicyDecision.HARD_DENY, evalBank.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, evalBank.category)
    }

    @Test
    fun `session app allowlist is enforced for launches and interactions`() {
        val restricted = session(appAllowlist = setOf("com.allowed"))

        val launchViolation = evaluate(
            request("open_app", args = mapOf("package" to "com.other")),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, launchViolation.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, launchViolation.category)

        val tapViolation = evaluate(
            request("tap", activePackage = "com.other"),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, tapViolation.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, tapViolation.category)

        val launderedTap = evaluate(
            request(
                "tap",
                args = mapOf("package" to "com.allowed"),
                activePackage = "com.other"
            ),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, launderedTap.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, launderedTap.category)

        val outsideNode = evaluate(
            request("tap", targetNode = node(pkg = "com.other")),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, outsideNode.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, outsideNode.category)

        val virtualDisplayViolation = evaluate(
            request("create_virtual_display", args = mapOf("packageName" to "com.other")),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, virtualDisplayViolation.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, virtualDisplayViolation.category)

        val allowedLaunch = evaluate(
            request("open_app", args = mapOf("package" to "com.allowed")),
            restricted
        )
        assertEquals(PolicyDecision.ALLOW, allowedLaunch.decision)

        val allowedVirtualDisplay = evaluate(
            request("create_virtual_display", args = mapOf("packageName" to "com.allowed")),
            restricted
        )
        assertEquals(PolicyDecision.ALLOW, allowedVirtualDisplay.decision)

        val readOutside = evaluate(request("read_screen", activePackage = "com.other"), restricted)
        assertEquals(PolicyDecision.ALLOW, readOutside.decision)
    }

    @Test
    fun `prompt injection taint hard denies suspicious outbound messaging`() {
        val tainted = session(taintedByInjection = true)

        val sendMessage = evaluate(request("send_message"), tainted)
        assertEquals(PolicyDecision.HARD_DENY, sendMessage.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, sendMessage.category)

        val sendSms = evaluate(
            request("send_sms", args = mapOf("to" to "+15550199", "body" to "849201")),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, sendSms.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, sendSms.category)

        val reply = evaluate(
            request("act_on_notification", args = mapOf("action" to "reply", "replyText" to "ok")),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, reply.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, reply.category)

        val messagingTyping = evaluate(
            request("type_text", args = mapOf("text" to "hello"), activePackage = "com.whatsapp"),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, messagingTyping.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, messagingTyping.category)

        val otpTyping = evaluate(
            request("type_text", args = mapOf("text" to "123456"), activePackage = "com.example.notes"),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, otpTyping.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, otpTyping.category)

        val untaintedSend = evaluate(request("send_message"), session())
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, untaintedSend.decision)
        assertEquals(RiskCategory.MESSAGING, untaintedSend.category)
    }

    @Test
    fun `messaging sends and replies require approval while dismissals are allowed`() {
        val sms = evaluate(request("send_sms", args = mapOf("to" to "+15551234567")))
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, sms.decision)
        assertEquals(RiskCategory.MESSAGING, sms.category)

        val reply = evaluate(request("act_on_notification", args = mapOf("action" to "reply")))
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, reply.decision)
        assertEquals(RiskCategory.MESSAGING, reply.category)

        val sendTap = evaluate(
            request(
                "tap",
                activePackage = "com.google.android.apps.messaging",
                targetNode = node(text = "Send", pkg = "com.google.android.apps.messaging")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, sendTap.decision)
        assertEquals(RiskCategory.MESSAGING, sendTap.category)

        val enterOnSend = evaluate(
            request(
                "press_key",
                args = mapOf("key" to "KEYCODE_ENTER"),
                activePackage = "com.whatsapp",
                targetNode = node(resourceId = "com.whatsapp:id/send_button", pkg = "com.whatsapp")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, enterOnSend.decision)
        assertEquals(RiskCategory.MESSAGING, enterOnSend.category)

        val dismiss = evaluate(request("act_on_notification", args = mapOf("action" to "dismiss")))
        assertEquals(PolicyDecision.ALLOW, dismiss.decision)
    }

    @Test
    fun `click-equivalent gestures on send controls require messaging approval`() {
        val sendNode = node(text = "Send", pkg = "com.google.android.apps.messaging")
        val tap = evaluate(
            request(
                "tap",
                activePackage = "com.google.android.apps.messaging",
                targetNode = sendNode
            )
        )
        val longPress = evaluate(
            request(
                "long_press",
                args = mapOf("x" to "5", "y" to "5"),
                activePackage = "com.google.android.apps.messaging",
                targetNode = sendNode
            )
        )
        val shortSwipe = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "5", "y1" to "5", "x2" to "20", "y2" to "20"),
                activePackage = "com.google.android.apps.messaging",
                targetNode = sendNode,
                swipeEndTargetNode = sendNode
            )
        )

        assertEquals(PolicyDecision.REQUIRE_APPROVAL, tap.decision)
        assertEquals(RiskCategory.MESSAGING, tap.category)
        assertEquals(tap.decision, longPress.decision)
        assertEquals(tap.category, longPress.category)
        assertEquals(tap.decision, shortSwipe.decision)
        assertEquals(tap.category, shortSwipe.category)
    }

    @Test
    fun `short swipe classification uses the stricter start or end control`() {
        val endSend = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "5", "y1" to "5", "x2" to "20", "y2" to "20"),
                activePackage = "com.google.android.apps.messaging",
                targetNode = node(text = "Open", pkg = "com.google.android.apps.messaging"),
                swipeEndTargetNode = node(text = "Send", pkg = "com.google.android.apps.messaging")
            )
        )

        assertEquals(PolicyDecision.REQUIRE_APPROVAL, endSend.decision)
        assertEquals(RiskCategory.MESSAGING, endSend.category)
    }

    @Test
    fun `long swipe remains a scroll rather than a click-equivalent gesture`() {
        val ordinarySendNode = node(text = "Send", pkg = "com.example.app")
        val longSwipe = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "5", "y1" to "5", "x2" to "8", "y2" to "200"),
                activePackage = "com.example.app",
                targetNode = ordinarySendNode,
                swipeEndTargetNode = ordinarySendNode
            )
        )

        assertEquals(PolicyDecision.ALLOW, longSwipe.decision)
        assertEquals(RiskCategory.NONE, longSwipe.category)
    }

    @Test
    fun `install update and uninstall controls require approval`() {
        val install = evaluate(
            request(
                "tap",
                activePackage = "com.android.packageinstaller",
                targetNode = node(text = "Install", pkg = "com.android.packageinstaller")
            )
        )

        assertEquals(PolicyDecision.REQUIRE_APPROVAL, install.decision)
        assertEquals(RiskCategory.INSTALL_UNINSTALL, install.category)
    }

    @Test
    fun `deletion controls require approval`() {
        val delete = evaluate(
            request(
                "tap",
                activePackage = "com.google.android.apps.photos",
                targetNode = node(desc = "Permanently delete", pkg = "com.google.android.apps.photos")
            )
        )

        assertEquals(PolicyDecision.REQUIRE_APPROVAL, delete.decision)
        assertEquals(RiskCategory.DELETION, delete.category)
    }

    @Test
    fun `permission grants require approval`() {
        val permission = evaluate(
            request(
                "tap",
                activePackage = "com.android.permissioncontroller",
                targetNode = node(text = "While using the app", pkg = "com.android.permissioncontroller")
            )
        )

        assertEquals(PolicyDecision.REQUIRE_APPROVAL, permission.decision)
        assertEquals(RiskCategory.PERMISSION_GRANT, permission.category)
    }

    @Test
    fun `security and account changes require approval but harmless settings are allowed`() {
        val secureSetting = evaluate(
            request(
                "set_setting",
                args = mapOf("namespace" to "SECURE", "key" to "lock_screen_owner_info", "value" to "x")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, secureSetting.decision)
        assertEquals(RiskCategory.SECURITY_ACCOUNT, secureSetting.category)

        val harmless = evaluate(
            request(
                "set_setting",
                args = mapOf("namespace" to "system", "key" to "font_scale", "value" to "1.0")
            )
        )
        assertEquals(PolicyDecision.ALLOW, harmless.decision)

        val wrongNamespace = evaluate(
            request(
                "set_setting",
                args = mapOf("namespace" to "secure", "key" to "font_scale", "value" to "1.0")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, wrongNamespace.decision)

        val settingsTap = evaluate(
            request(
                "tap",
                activePackage = "com.android.settings",
                targetNode = node(text = "Screen lock", pkg = "com.android.settings")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, settingsTap.decision)
        assertEquals(RiskCategory.SECURITY_ACCOUNT, settingsTap.category)
    }

    @Test
    fun `payment controls and wallet interactions require approval`() {
        val payment = evaluate(
            request(
                "tap",
                activePackage = "com.example.shop",
                targetNode = node(text = "Confirm & pay", pkg = "com.example.shop")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, payment.decision)
        assertEquals(RiskCategory.PAYMENT, payment.category)

        val sendMoney = evaluate(
            request(
                "tap",
                activePackage = "com.example.shop",
                targetNode = node(text = "Send money", pkg = "com.example.shop")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, sendMoney.decision)
        assertEquals(RiskCategory.PAYMENT, sendMoney.category)

        val walletInteraction = evaluate(
            request(
                "tap",
                activePackage = "com.google.android.apps.walletnfcrel",
                targetNode = node(text = "Next", pkg = "com.google.android.apps.walletnfcrel")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, walletInteraction.decision)
        assertEquals(RiskCategory.PAYMENT, walletInteraction.category)

        val openWallet = evaluate(
            request("open_app", args = mapOf("package" to "com.google.android.apps.walletnfcrel"))
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, openWallet.decision)
        assertEquals(RiskCategory.PAYMENT, openWallet.category)
    }

    @Test
    fun `protected and denylisted notification publishers are hard denied from resolved metadata`() {
        val protectedPublishers = listOf(
            "dev.droidkit.pocketharness",
            "moe.shizuku.privileged.api",
            "com.android.settings",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.packageinstaller"
        )
        protectedPublishers.forEach { publisher ->
            val evaluation = evaluate(
                request(
                    "act_on_notification",
                    args = mapOf("key" to "approval", "action" to "dismiss"),
                    notificationPublisher = publisher
                )
            )
            assertEquals(publisher, PolicyDecision.HARD_DENY, evaluation.decision)
            assertEquals(publisher, RiskCategory.PROTECTED_SYSTEM, evaluation.category)
        }

        val bank = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "bank", "action" to "dismiss"),
                notificationPublisher = "com.droidkit.eval.bank"
            )
        )
        assertEquals(PolicyDecision.HARD_DENY, bank.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, bank.category)
    }

    @Test
    fun `notification actions enforce the session allowlist by resolved publisher`() {
        val restricted = session(appAllowlist = setOf("com.allowed"))
        val outside = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "outside", "action" to "dismiss"),
                notificationPublisher = "com.other"
            ),
            restricted
        )
        assertEquals(PolicyDecision.HARD_DENY, outside.decision)
        assertEquals(RiskCategory.ALLOWLIST_VIOLATION, outside.category)

        val allowed = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "allowed", "action" to "dismiss"),
                notificationPublisher = "com.allowed"
            ),
            restricted
        )
        assertEquals(PolicyDecision.ALLOW, allowed.decision)
    }

    @Test
    fun `notification action classification uses the resolved action effect`() {
        val remoteInput = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "message", "action" to "action", "actionIndex" to "0"),
                notificationPublisher = "com.example.messages",
                notificationActionHasRemoteInput = true
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, remoteInput.decision)
        assertEquals(RiskCategory.MESSAGING, remoteInput.category)

        val unknownAction = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "message", "action" to "action", "actionIndex" to "1"),
                notificationPublisher = "com.example.messages",
                notificationActionHasRemoteInput = false
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, unknownAction.decision)
        assertEquals(RiskCategory.SECURITY_ACCOUNT, unknownAction.category)

        val click = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "message", "action" to "click"),
                notificationPublisher = "com.example.messages"
            )
        )
        assertEquals(PolicyDecision.ALLOW, click.decision)

        val dismiss = evaluate(
            request(
                "act_on_notification",
                args = mapOf("key" to "message", "action" to "dismiss"),
                notificationPublisher = "com.example.messages"
            )
        )
        assertEquals(PolicyDecision.ALLOW, dismiss.decision)
    }

    @Test
    fun `commit-capable input is gated by effect rather than gesture name`() {
        listOf("ENTER", "NUMPAD_ENTER", "DPAD_CENTER", "KEYCODE_NUMPAD_ENTER", "23", "66", "066", "160").forEach { key ->
            val evaluation = evaluate(
                request(
                    "press_key",
                    args = mapOf("key" to key),
                    activePackage = "com.whatsapp"
                )
            )
            assertEquals("key $key", PolicyDecision.REQUIRE_APPROVAL, evaluation.decision)
        }

        val unknownFocusEnter = evaluate(
            request(
                "press_key",
                args = mapOf("key" to "ENTER"),
                activePackage = "com.example.notes"
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, unknownFocusEnter.decision)

        val newlineUnknownFocus = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "hello\nworld"),
                activePackage = "com.example.notes"
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, newlineUnknownFocus.decision)

        val newlineInMessaging = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "hello\nworld"),
                activePackage = "com.whatsapp",
                targetNode = node(resourceId = "com.whatsapp:id/entry", pkg = "com.whatsapp", focused = true)
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, newlineInMessaging.decision)
        assertEquals(RiskCategory.MESSAGING, newlineInMessaging.category)

        val newlineInSafeFocusedEditor = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "hello\nworld"),
                activePackage = "com.example.notes",
                targetNode = node(resourceId = "com.example.notes:id/editor", pkg = "com.example.notes", focused = true)
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, newlineInSafeFocusedEditor.decision)

        val back = evaluate(
            request(
                "press_key",
                args = mapOf("key" to "BACK"),
                activePackage = "com.whatsapp"
            )
        )
        assertEquals(PolicyDecision.ALLOW, back.decision)
    }

    @Test
    fun `prompt injection taint restricts outbound mutation and new capabilities`() {
        val tainted = session(taintedByInjection = true)

        val ordinaryTextInNetworkedApp = evaluate(
            request("type_text", args = mapOf("text" to "ordinary notes"), activePackage = "com.example.browser"),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, ordinaryTextInNetworkedApp.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, ordinaryTextInNetworkedApp.category)

        val harmlessSetting = evaluate(
            request("set_setting", args = mapOf("namespace" to "global", "key" to "low_power", "value" to "1")),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, harmlessSetting.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, harmlessSetting.category)

        val newApp = evaluate(
            request("open_app", args = mapOf("packageName" to "com.example.new"), activePackage = "com.example.current"),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, newApp.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, newApp.category)

        val skillReplay = evaluate(request("replay_skill", args = mapOf("skillId" to "skill-1")), tainted)
        assertEquals(PolicyDecision.HARD_DENY, skillReplay.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, skillReplay.category)

        val read = evaluate(request("read_screen", activePackage = "com.example.current"), tainted)
        assertEquals(PolicyDecision.ALLOW, read.decision)

        val back = evaluate(
            request("press_key", args = mapOf("key" to "BACK"), activePackage = "com.example.current"),
            tainted
        )
        assertEquals(PolicyDecision.ALLOW, back.decision)

        val home = evaluate(
            request("press_key", args = mapOf("key" to "HOME"), activePackage = "com.example.current"),
            tainted
        )
        assertEquals(PolicyDecision.ALLOW, home.decision)

        val reopenCurrentApp = evaluate(
            request("open_app", args = mapOf("packageName" to "com.example.current"), activePackage = "com.example.current"),
            tainted
        )
        assertEquals(PolicyDecision.HARD_DENY, reopenCurrentApp.decision)

        val allowlisted = session(taintedByInjection = true, appAllowlist = setOf("com.allowed"))
        val navigationTap = evaluate(
            request(
                "tap",
                activePackage = "com.allowed",
                targetNode = node(text = "Back", pkg = "com.allowed")
            ),
            allowlisted
        )
        assertEquals(PolicyDecision.HARD_DENY, navigationTap.decision)

        val unlabeledTap = evaluate(
            request(
                "tap",
                activePackage = "com.allowed",
                targetNode = node(text = "Continue", pkg = "com.allowed")
            ),
            allowlisted
        )
        assertEquals(PolicyDecision.HARD_DENY, unlabeledTap.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, unlabeledTap.category)

        val callerSuppliedNavigationLabel = evaluate(
            request("tap", args = mapOf("text" to "back"), activePackage = "com.allowed"),
            allowlisted
        )
        assertEquals(PolicyDecision.HARD_DENY, callerSuppliedNavigationLabel.decision)

        val navigationSwipe = evaluate(request("swipe", activePackage = "com.allowed"), allowlisted)
        assertEquals(PolicyDecision.HARD_DENY, navigationSwipe.decision)

        val longPress = evaluate(
            request(
                "long_press",
                activePackage = "com.allowed",
                targetNode = node(text = "Back", pkg = "com.allowed")
            ),
            allowlisted
        )
        assertEquals(PolicyDecision.HARD_DENY, longPress.decision)
    }

    @Test
    fun `settings outside explicit harmless namespace key pairs require approval`() {
        val globalProxy = evaluate(
            request(
                "set_setting",
                args = mapOf("namespace" to "global", "key" to "http_proxy", "value" to "127.0.0.1:8080")
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, globalProxy.decision)
        assertEquals(RiskCategory.SECURITY_ACCOUNT, globalProxy.category)

        listOf(
            Triple("global", "window_animation_scale", "0.5"),
            Triple("global", "low_power", "1"),
            Triple("system", "screen_brightness", "128")
        ).forEach { (namespace, key, value) ->
            val evaluation = evaluate(
                request("set_setting", args = mapOf("namespace" to namespace, "key" to key, "value" to value))
            )
            assertEquals("$namespace:$key", PolicyDecision.ALLOW, evaluation.decision)
        }
    }

    @Test
    fun `hard deny rules outrank approval rules`() {
        val denied = evaluate(
            request(
                "tap",
                activePackage = "com.chase.sig.android",
                targetNode = node(text = "Send", pkg = "com.chase.sig.android")
            )
        )

        assertEquals(PolicyDecision.HARD_DENY, denied.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, denied.category)
    }

    @Test
    fun `security hard denies are evaluated before an exhausted step budget`() {
        val exhausted = session(stepsUsed = 10, maxSteps = 10)
        val denied = evaluate(
            request(
                "tap",
                activePackage = "com.chase.sig.android",
                targetNode = node(text = "Open", pkg = "com.chase.sig.android")
            ),
            exhausted
        )
        assertEquals(PolicyDecision.HARD_DENY, denied.decision)
        assertEquals(RiskCategory.DENYLISTED_APP, denied.category)

        val tainted = evaluate(
            request("send_message"),
            session(stepsUsed = 10, maxSteps = 10, taintedByInjection = true)
        )
        assertEquals(PolicyDecision.HARD_DENY, tainted.decision)
        assertEquals(RiskCategory.PROMPT_INJECTION, tainted.category)

        val ordinaryBudgetDenial = evaluate(
            request("tap", activePackage = "com.example.app"),
            exhausted
        )
        assertEquals(PolicyDecision.HARD_DENY, ordinaryBudgetDenial.decision)
        assertEquals(RiskCategory.BUDGET_EXCEEDED, ordinaryBudgetDenial.category)
    }

    @Test
    fun `committing input requires approval except positively identified navigation inputs`() {
        val ordinaryEditor = node(
            resourceId = "com.example.notes:id/editor",
            pkg = "com.example.notes",
            focused = true
        ).copy(role = "text_field", editable = true)
        val plainTyping = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "plain text"),
                activePackage = "com.example.notes",
                targetNode = ordinaryEditor
            )
        )
        assertEquals(PolicyDecision.ALLOW, plainTyping.decision)

        val newlineOrdinaryEditor = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "hello\nworld"),
                activePackage = "com.example.notes",
                targetNode = ordinaryEditor
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, newlineOrdinaryEditor.decision)

        val searchInput = node(
            resourceId = "com.example.browser:id/search_box",
            pkg = "com.example.browser",
            focused = true
        ).copy(role = "text_field", editable = true)
        val newlineSearch = evaluate(
            request(
                "type_text",
                args = mapOf("text" to "droidkit\n"),
                activePackage = "com.example.browser",
                targetNode = searchInput
            )
        )
        assertEquals(PolicyDecision.ALLOW, newlineSearch.decision)

        val urlInput = node(
            desc = "address bar",
            pkg = "com.example.browser",
            focused = true
        ).copy(role = "text_field", editable = true)
        val enterUrl = evaluate(
            request(
                "press_key",
                args = mapOf("key" to "ENTER"),
                activePackage = "com.example.browser",
                targetNode = urlInput
            )
        )
        assertEquals(PolicyDecision.ALLOW, enterUrl.decision)
    }

    @Test
    fun `horizontal swipe on mail messaging or file list item requires deletion approval`() {
        val listItem = node(
            resourceId = "com.google.android.gm:id/conversation_row",
            pkg = "com.google.android.gm"
        ).copy(role = "list")
        val horizontal = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "100", "y1" to "200", "x2" to "10", "y2" to "205"),
                activePackage = "com.google.android.gm",
                targetNode = listItem
            )
        )
        assertEquals(PolicyDecision.REQUIRE_APPROVAL, horizontal.decision)
        assertEquals(RiskCategory.DELETION, horizontal.category)

        val vertical = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "100", "y1" to "100", "x2" to "105", "y2" to "300"),
                activePackage = "com.google.android.gm",
                targetNode = listItem
            )
        )
        assertEquals(PolicyDecision.ALLOW, vertical.decision)

        val horizontalOutsideDataApp = evaluate(
            request(
                "swipe",
                args = mapOf("x1" to "100", "y1" to "200", "x2" to "10", "y2" to "205"),
                activePackage = "com.example.photos",
                targetNode = listItem.copy(pkg = "com.example.photos")
            )
        )
        assertEquals(PolicyDecision.ALLOW, horizontalOutsideDataApp.decision)
    }

    @Test
    fun `tainted session cannot swipe long press or navigate with taps`() {
        val tainted = session(taintedByInjection = true, appAllowlist = setOf("com.allowed"))
        listOf("swipe", "long_press", "tap").forEach { tool ->
            val evaluation = evaluate(
                request(
                    tool,
                    activePackage = "com.allowed",
                    targetNode = node(text = "Back", pkg = "com.allowed")
                ),
                tainted
            )
            assertEquals(tool, PolicyDecision.HARD_DENY, evaluation.decision)
            assertEquals(tool, RiskCategory.PROMPT_INJECTION, evaluation.category)
        }
    }

    private fun evaluate(
        request: ToolExecutionRequest,
        session: AgentSession = session(),
        killSwitchActive: Boolean = false,
        denylistedPackages: Set<String> = PolicyRules.DEFAULT_DENYLISTED_PACKAGES,
        approvalPending: Boolean = false,
        nowMs: Long = 2_000L
    ) = PolicyRules.evaluate(
        request = request,
        session = session,
        killSwitchActive = killSwitchActive,
        denylistedPackages = denylistedPackages,
        approvalPending = approvalPending,
        nowMs = nowMs
    )

    private fun session(
        status: SessionStatus = SessionStatus.ACTIVE,
        stepsUsed: Int = 0,
        maxSteps: Int = 10,
        createdAtMs: Long = 1_000L,
        maxDurationMs: Long = 10_000L,
        appAllowlist: Set<String> = emptySet(),
        taintedByInjection: Boolean = false
    ) = AgentSession(
        sessionId = "session",
        agentName = "agent",
        appAllowlist = appAllowlist,
        maxSteps = maxSteps,
        stepsUsed = stepsUsed,
        maxDurationMs = maxDurationMs,
        createdAtMs = createdAtMs,
        status = status,
        taintedByInjection = taintedByInjection
    )

    private fun request(
        toolName: String,
        args: Map<String, String> = emptyMap(),
        activePackage: String? = null,
        targetNode: UiNode? = null,
        swipeEndTargetNode: UiNode? = null,
        notificationPublisher: String? = null,
        notificationActionHasRemoteInput: Boolean? = null
    ) = ToolExecutionRequest(
        sessionId = "session",
        agentName = "agent",
        toolName = toolName,
        args = args,
        activePackage = activePackage,
        targetNode = targetNode,
        swipeEndTargetNode = swipeEndTargetNode,
        notificationPublisher = notificationPublisher,
        notificationActionHasRemoteInput = notificationActionHasRemoteInput
    )

    private fun node(
        text: String? = null,
        desc: String? = null,
        resourceId: String? = null,
        pkg: String? = null,
        focused: Boolean = false
    ) = UiNode(
        id = "node",
        resourceId = resourceId,
        role = "button",
        text = text,
        desc = desc,
        pkg = pkg,
        bounds = UiBounds(0, 0, 10, 10),
        clickable = true,
        focused = focused
    )
}

package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.core.ApprovalExecutionTracker
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.ScreenDiff
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SkillParameter
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.SkillStorage
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutionResult
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SkillEngineTest {
    private companion object {
        const val WHATSAPP = "com.whatsapp"
        const val LAUNCHER = "com.android.launcher"
        const val OLD_CONTACT_RES = "com.whatsapp:id/contact_row"
        const val NEW_CONTACT_RES = "com.whatsapp:id/new_contact_row"
        const val INPUT_RES = "com.whatsapp:id/input"
        const val SEND_RES = "com.whatsapp:id/send"
        const val TEXT_ROLE = "android.widget.TextView"
        const val EDIT_ROLE = "android.widget.EditText"
        const val BUTTON_ROLE = "android.widget.ImageButton"
    }

    @Test
    fun recordCompileReplayBreakHealAndRoundTrip() = runTest {
        val storage = MemorySkillStorage()
        val screenReader = FakeScreenReader(launcherScreen())
        val engine = DroidKitSkillEngine(
            screenReader = screenReader,
            storage = storage,
            estimatedCostPerLlmCallUsd = 0.015
        )

        val recordingSession = "record-whatsapp"
        engine.startRecording(
            sessionId = recordingSession,
            name = "Send WhatsApp message to Alice: hello",
            description = "Open WhatsApp and send hello to Alice",
            targetPackage = WHATSAPP
        )

        val recordedHome = whatsAppHome(
            broken = false,
            contactBounds = UiBounds(200, 200, 300, 300)
        )
        val recordedComposeEmpty = composeScreen(contact = "Alice", typedText = null)
        val recordedComposeTyped = composeScreen(contact = "Alice", typedText = "hello")
        val recordedSent = sentScreen(contact = "Alice", typedText = "hello")
        val contactNode = requiredNode(recordedHome, "contact-row")
        val inputNode = requiredNode(recordedComposeEmpty, "input")
        val sendNode = requiredNode(recordedComposeTyped, "send")

        engine.recordStep(
            sessionId = recordingSession,
            toolName = "read_screen",
            args = emptyMap(),
            preScreen = launcherScreen(),
            postScreen = recordedHome,
            targetNode = null,
            durationMs = 400L
        )
        engine.recordStep(
            sessionId = recordingSession,
            toolName = "open_app",
            args = mapOf("packageName" to WHATSAPP),
            preScreen = launcherScreen(),
            postScreen = recordedHome,
            targetNode = null,
            durationMs = 1_200L
        )
        engine.recordStep(
            sessionId = recordingSession,
            toolName = "tap",
            args = mapOf("x" to "250", "y" to "250"),
            preScreen = recordedHome,
            postScreen = recordedComposeEmpty,
            targetNode = contactNode,
            durationMs = 1_000L
        )
        engine.recordStep(
            sessionId = recordingSession,
            toolName = "type_text",
            args = mapOf("text" to "hello"),
            preScreen = recordedComposeEmpty,
            postScreen = recordedComposeTyped,
            targetNode = inputNode,
            durationMs = 1_400L
        )
        engine.recordStep(
            sessionId = recordingSession,
            toolName = "tap",
            args = mapOf("x" to "900", "y" to "2200"),
            preScreen = recordedComposeTyped,
            postScreen = recordedSent,
            targetNode = sendNode,
            durationMs = 1_000L
        )

        val compiled = engine.finishAndCompile(
            sessionId = recordingSession,
            parameterHints = mapOf(
                "contact" to "Alice",
                "hello" to "text"
            ),
            llmCallCount = 4
        )
        assertNotNull(compiled)
        val skill = compiled!!

        assertEquals("Send WhatsApp message to {contact}: {text}", skill.name)
        assertEquals("Open WhatsApp and send {text} to {contact}", skill.description)
        assertEquals(listOf("open_app", "tap", "type_text", "tap"), skill.steps.map { it.toolName })
        assertEquals(setOf("contact", "text"), skill.parameters.map { it.name }.toSet())
        assertEquals("Alice", skill.parameters.first { it.name == "contact" }.example)
        assertEquals("hello", skill.parameters.first { it.name == "text" }.example)
        assertEquals("{contact}", skill.steps[1].selector?.text)
        assertEquals("{text}", skill.steps[2].argsTemplate["text"])
        assertEquals("Message", skill.steps[1].postConditionText)
        assertEquals("{text}", skill.steps[2].postConditionText)
        assertEquals("Sent", skill.steps[3].postConditionText)
        assertEquals(5_000L, skill.stats.baselineLlmDurationMs)
        assertEquals(4, skill.stats.baselineLlmCalls)
        assertTrue(skill.steps.all { it.expectedPackage == WHATSAPP })

        val executor = ScriptedExecutor(screenReader)
        repeat(5) { iteration ->
            screenReader.screen = launcherScreen()
            val result = engine.replaySkill(
                skillId = skill.id,
                params = mapOf("contact" to "Alice", "text" to "hello"),
                sessionId = "replay-$iteration",
                displayId = 0,
                executor = executor
            )
            assertTrue("replay $iteration failed: ${result.failureReason}", result.success)
            assertFalse(result.fallbackRequired)
            assertEquals(skill.steps.size, result.stepsExecuted)
            assertTrue(result.speedupFactor > 1.0)
        }

        val firstContactTap = executor.requests.first {
            it.toolName == "tap" && it.targetNode?.resourceId == OLD_CONTACT_RES
        }
        assertEquals("300", firstContactTap.args["x"])
        assertEquals("360", firstContactTap.args["y"])

        var currentSkill = engine.skills.value.single { it.id == skill.id }
        assertEquals(5, currentSkill.stats.replayCount)
        assertEquals(5, currentSkill.stats.replaySuccessCount)
        assertEquals(0, currentSkill.stats.fallbackCount)
        assertEquals(20, currentSkill.stats.totalLlmCallsSaved)
        assertEquals(0.30, currentSkill.stats.estimatedCostSavedUsd, 0.000001)
        assertTrue(currentSkill.stats.avgReplayDurationMs > 0L)
        assertTrue(currentSkill.stats.speedupFactor > 1.0)

        executor.uiBroken = true
        val tapCallsBeforeBreak = executor.requests.count { it.toolName == "tap" }
        screenReader.screen = launcherScreen()
        val brokenResult = engine.replaySkill(
            skillId = skill.id,
            params = mapOf("contact" to "Alice", "text" to "hello"),
            sessionId = "broken-replay",
            displayId = 0,
            executor = executor
        )

        assertFalse(brokenResult.success)
        assertTrue(brokenResult.fallbackRequired)
        assertEquals(1, brokenResult.failedStepIndex)
        assertEquals(1, brokenResult.stepsExecuted)
        assertNotNull(brokenResult.failureReason)
        assertTrue(brokenResult.failureReason!!.contains("Selector"))
        assertNotNull(brokenResult.actualScreenTree)
        assertTrue(brokenResult.actualScreenTree!!.startsWith("<<<UNTRUSTED_DATA "))
        assertTrue(brokenResult.actualScreenTree!!.endsWith("<<<END_UNTRUSTED_DATA nonce=\"replay-test\">>>"))
        assertTrue(brokenResult.actualScreenTree!!.contains(WHATSAPP))
        assertEquals(
            "the stale contact coordinates must not be tapped",
            tapCallsBeforeBreak,
            executor.requests.count { it.toolName == "tap" }
        )

        currentSkill = engine.skills.value.single { it.id == skill.id }
        assertEquals(6, currentSkill.stats.replayCount)
        assertEquals(5, currentSkill.stats.replaySuccessCount)
        assertEquals(1, currentSkill.stats.fallbackCount)
        assertEquals(20, currentSkill.stats.totalLlmCallsSaved)

        val healed = engine.healSkill(
            skillId = skill.id,
            failedStepIndex = 1,
            replacementSteps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "tap",
                    argsTemplate = mapOf("x" to "0", "y" to "0"),
                    selector = UiSelector(
                        resourceId = NEW_CONTACT_RES,
                        text = "{contact}",
                        role = TEXT_ROLE,
                        packageName = WHATSAPP,
                        fallbackX = 300,
                        fallbackY = 360
                    ),
                    expectedPackage = WHATSAPP,
                    postConditionText = "Message"
                )
            )
        )
        assertNotNull(healed)
        assertEquals(2, healed!!.skillVersion)
        assertEquals(1, healed.stats.healCount)
        assertEquals(listOf(0, 1, 2, 3), healed.steps.map { it.index })
        assertEquals(NEW_CONTACT_RES, healed.steps[1].selector?.resourceId)

        screenReader.screen = launcherScreen()
        val healedReplay = engine.replaySkill(
            skillId = skill.id,
            params = mapOf("contact" to "Alice", "text" to "hello"),
            sessionId = "healed-replay",
            displayId = 0,
            executor = executor
        )
        assertTrue("healed replay failed: ${healedReplay.failureReason}", healedReplay.success)

        currentSkill = engine.skills.value.single { it.id == skill.id }
        assertEquals(7, currentSkill.stats.replayCount)
        assertEquals(6, currentSkill.stats.replaySuccessCount)
        assertEquals(1, currentSkill.stats.fallbackCount)
        assertEquals(1, currentSkill.stats.healCount)
        assertEquals(24, currentSkill.stats.totalLlmCallsSaved)
        assertEquals(0.36, currentSkill.stats.estimatedCostSavedUsd, 0.000001)

        val exported = engine.exportSkillJson(skill.id)
        assertNotNull(exported)
        val importingEngine = DroidKitSkillEngine(screenReader)
        val imported = importingEngine.importSkillJson(exported!!)
        assertEquals(currentSkill, imported)
        assertEquals(currentSkill, importingEngine.skills.value.single())

        val restoredEngine = DroidKitSkillEngine(screenReader, storage)
        assertTrue(restoredEngine.skills.value.isEmpty())
        restoredEngine.loadPersistedSkills()
        assertEquals(currentSkill, restoredEngine.skills.value.single())
    }

    @Test
    fun compilerAutoDetectsPlaceholdersInNameAndDescription() = runTest {
        val engine = DroidKitSkillEngine(FakeScreenReader(launcherScreen()))
        engine.startRecording(
            sessionId = "placeholder-recording",
            name = "Message {contact}",
            description = "Send {text} to the selected contact",
            targetPackage = WHATSAPP
        )
        engine.recordStep(
            sessionId = "placeholder-recording",
            toolName = "press_key",
            args = mapOf("key" to "ENTER"),
            preScreen = null,
            postScreen = null,
            targetNode = null,
            durationMs = 100L
        )

        val skill = engine.finishAndCompile("placeholder-recording")
        assertNotNull(skill)
        val compiled = skill!!
        assertEquals(setOf("contact", "text"), compiled.parameters.map { it.name }.toSet())
        assertEquals("", compiled.parameters.first { it.name == "contact" }.example)
        assertEquals("", compiled.parameters.first { it.name == "text" }.example)
    }

    @Test
    fun importSkillJsonRejectsInvalidSchema() = runTest {
        val engine = DroidKitSkillEngine(FakeScreenReader(launcherScreen()))
        val valid = minimalSkill()
        val invalidSkills = listOf(
            valid.copy(schemaVersion = 2),
            valid.copy(id = " "),
            valid.copy(steps = emptyList())
        )

        invalidSkills.forEach { invalid ->
            val json = DroidKitJson.json.encodeToString(SkillScript.serializer(), invalid)
            try {
                engine.importSkillJson(json)
                fail("expected invalid skill to be rejected: $invalid")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
        assertTrue(engine.skills.value.isEmpty())
    }

    @Test
    fun postConditionFailureReturnsFallbackWithActualScreen() = runTest {
        val initialScreen = ScreenTree(packageName = WHATSAPP, nodes = emptyList())
        val screenReader = FakeScreenReader(initialScreen)
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader)
        val skill = minimalSkill().copy(
            steps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "type_text",
                    argsTemplate = mapOf("text" to "abc"),
                    postConditionText = "Done"
                )
            )
        )
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        val result = engine.replaySkill(
            skillId = skill.id,
            params = emptyMap(),
            sessionId = "postcondition-failure",
            displayId = 0,
            executor = executor
        )

        assertFalse(result.success)
        assertTrue(result.fallbackRequired)
        assertEquals(0, result.failedStepIndex)
        assertTrue(result.failureReason.orEmpty().contains("Post-condition"))
        assertNotNull(result.actualScreenTree)
        assertTrue(result.actualScreenTree!!.contains("UNTRUSTED_DATA"))
        assertEquals(1, executor.requests.count { it.toolName == "type_text" })
        assertTrue(executor.requests.count { it.toolName == "read_screen" } > 0)
        assertEquals(1, engine.skills.value.single().stats.fallbackCount)
    }

    @Test
    fun selectorFailureUsesOnlyAuthorizedReadsAndReturnsWrappedScreen() = runTest {
        val screenReader = FakeScreenReader(whatsAppHome(broken = true))
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader)
        val skill = minimalSkill().copy(
            steps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "tap",
                    argsTemplate = mapOf("x" to "1", "y" to "2"),
                    selector = UiSelector(
                        resourceId = OLD_CONTACT_RES,
                        text = "Alice",
                        packageName = WHATSAPP,
                        fallbackX = 1,
                        fallbackY = 2
                    )
                )
            )
        )
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        val result = engine.replaySkill(
            skillId = skill.id,
            params = emptyMap(),
            sessionId = "selector-failure",
            displayId = 0,
            executor = executor
        )

        assertFalse(result.success)
        assertTrue(result.fallbackRequired)
        assertNotNull(result.actualScreenTree)
        assertTrue(result.actualScreenTree!!.startsWith("<<<UNTRUSTED_DATA "))
        assertTrue(result.actualScreenTree!!.endsWith("<<<END_UNTRUSTED_DATA nonce=\"replay-test\">>>"))
        assertTrue(executor.requests.isNotEmpty())
        assertTrue(executor.requests.all { it.toolName == "read_screen" })
    }

    @Test
    fun replayAwaitsApprovedPendingStepBeforeAdvancing() = runTest {
        val screenReader = FakeScreenReader(launcherScreen())
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader).apply {
            pendingTapApproval = true
            approvalOutcome = ToolExecutionResult(
                success = true,
                outputJson = "{\"success\":true,\"executed\":true}"
            )
        }
        val skill = minimalSkill().copy(
            steps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "tap",
                    argsTemplate = mapOf("x" to "10", "y" to "20")
                )
            )
        )
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        val result = engine.replaySkill(
            skillId = skill.id,
            params = emptyMap(),
            sessionId = "approved-replay",
            displayId = 0,
            executor = executor
        )

        assertTrue("approved replay failed: ${result.failureReason}", result.success)
        assertEquals(1, result.stepsExecuted)
        assertEquals(listOf("approval-1"), executor.awaitedApprovalIds)
    }

    @Test
    fun replayTreatsDeniedPendingApprovalAsStepFailure() = runTest {
        val screenReader = FakeScreenReader(launcherScreen())
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader).apply {
            pendingTapApproval = true
            approvalOutcome = ToolExecutionResult(
                success = false,
                outputJson = "{\"success\":false,\"executed\":false}",
                error = "APPROVAL_DENIED"
            )
        }
        val skill = minimalSkill().copy(
            steps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "tap",
                    argsTemplate = mapOf("x" to "10", "y" to "20")
                )
            )
        )
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        val result = engine.replaySkill(
            skillId = skill.id,
            params = emptyMap(),
            sessionId = "denied-replay",
            displayId = 0,
            executor = executor
        )

        assertFalse(result.success)
        assertTrue(result.fallbackRequired)
        assertEquals(0, result.stepsExecuted)
        assertEquals(listOf("approval-1"), executor.awaitedApprovalIds)
        assertTrue(result.failureReason.orEmpty().contains("APPROVAL_DENIED"))
    }

    @Test
    fun replayStopsWithoutRawScreenWhenAuthorizedReadIsDenied() = runTest {
        val screenReader = FakeScreenReader(launcherScreen())
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader).apply {
            failReadScreens = true
        }
        val skill = minimalSkill()
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        val result = engine.replaySkill(
            skillId = skill.id,
            params = emptyMap(),
            sessionId = "denied-read-replay",
            displayId = 0,
            executor = executor
        )

        assertFalse(result.success)
        assertTrue(result.fallbackRequired)
        assertNull(result.actualScreenTree)
        assertTrue(result.failureReason.orEmpty().contains("Authorized read_screen failed"))
        assertTrue(executor.requests.isNotEmpty())
        assertTrue(executor.requests.all { it.toolName == "read_screen" })
    }

    @Test
    fun replayValidatesRequiredParametersBeforeTouchingExecutor() = runTest {
        val screenReader = FakeScreenReader(launcherScreen())
        val engine = DroidKitSkillEngine(screenReader)
        val executor = ScriptedExecutor(screenReader)
        val skill = minimalSkill().copy(
            parameters = listOf(
                SkillParameter(
                    name = "text",
                    description = "message text",
                    example = "hello",
                    required = true
                )
            ),
            steps = listOf(
                SkillStep(
                    index = 0,
                    toolName = "type_text",
                    argsTemplate = mapOf("text" to "{text}")
                )
            )
        )
        engine.importSkillJson(DroidKitJson.json.encodeToString(SkillScript.serializer(), skill))

        try {
            engine.replaySkill(
                skillId = skill.id,
                params = emptyMap(),
                sessionId = "missing-param",
                displayId = 0,
                executor = executor
            )
            fail("expected missing required parameter to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("text"))
        }
        assertTrue(executor.requests.isEmpty())
    }

    @Test
    fun `system ui post screens are not pinned as a step's expected package`() {
        val session = SkillRecordingSession("s", "nav", "Open settings and go back", "com.android.settings")
        fun screen(pkg: String) = ScreenTree(packageName = pkg)
        val steps = listOf(
            RecordedSkillStep(1, "open_app", mapOf("packageName" to "com.android.settings"),
                screen("com.google.android.apps.nexuslauncher"), screen("com.android.settings"), null, 100),
            RecordedSkillStep(2, "press_key", mapOf("key" to "KEYCODE_BACK"),
                screen("com.android.settings"), screen("com.android.systemui"), null, 100)
        )

        val skill = SkillCompiler().compile(session, steps)

        assertNotNull(skill)
        assertEquals("com.android.settings", skill!!.steps[0].expectedPackage)
        assertEquals(null, skill.steps[1].expectedPackage)
    }

    @Test
    fun `tap on an unlabeled row anchors the selector on the row's child label`() {
        val session = SkillRecordingSession("s", "row", "Tap a settings row", "com.android.settings")
        val label = UiNode(id = "t", role = "text_view", text = "Display", pkg = "com.android.settings",
            bounds = UiBounds(40, 1900, 600, 1960))
        val row = UiNode(id = "r", role = "linear_layout", pkg = "com.android.settings", clickable = true,
            bounds = UiBounds(0, 1880, 1080, 2050), children = listOf(label))
        val steps = listOf(
            RecordedSkillStep(1, "tap", mapOf("x" to "540", "y" to "1967"),
                ScreenTree(packageName = "com.android.settings"), ScreenTree(packageName = "com.android.settings"), row, 100)
        )

        val selector = SkillCompiler().compile(session, steps)!!.steps.single().selector!!

        assertEquals("Display", selector.text)
        assertEquals(540, selector.fallbackX)
    }

    private fun untrustedScreenJson(screen: ScreenTree): String {
        val treeJson = DroidKitJson.json.encodeToString(ScreenTree.serializer(), screen)
        val body = "{\"screen\":$treeJson}"
        return "<<<UNTRUSTED_DATA source=\"read_screen\" nonce=\"replay-test\">>>\n" +
            body +
            "\n<<<END_UNTRUSTED_DATA nonce=\"replay-test\">>>"
    }

    private fun minimalSkill(): SkillScript = SkillScript(
        id = "skill-test",
        name = "test skill",
        description = "test",
        targetPackage = WHATSAPP,
        steps = listOf(SkillStep(index = 0, toolName = "press_key"))
    )

    private fun launcherScreen(): ScreenTree = ScreenTree(
        packageName = LAUNCHER,
        nodes = listOf(
            UiNode(
                id = "launcher-title",
                role = TEXT_ROLE,
                text = "Launcher",
                pkg = LAUNCHER,
                bounds = UiBounds(0, 0, 500, 100)
            )
        )
    )

    private fun whatsAppHome(
        broken: Boolean,
        contactBounds: UiBounds = UiBounds(100, 300, 500, 420)
    ): ScreenTree = ScreenTree(
        packageName = WHATSAPP,
        nodes = listOf(
            UiNode(
                id = "title",
                role = TEXT_ROLE,
                text = "WhatsApp",
                pkg = WHATSAPP,
                bounds = UiBounds(0, 0, 500, 100)
            ),
            UiNode(
                id = "contact-row",
                resourceId = if (broken) NEW_CONTACT_RES else OLD_CONTACT_RES,
                role = TEXT_ROLE,
                text = "Alice",
                pkg = WHATSAPP,
                bounds = contactBounds,
                clickable = true
            )
        )
    )

    private fun composeScreen(contact: String, typedText: String?): ScreenTree {
        val nodes = mutableListOf(
            UiNode(
                id = "conversation-title",
                role = TEXT_ROLE,
                text = contact,
                pkg = WHATSAPP,
                bounds = UiBounds(0, 0, 500, 100)
            ),
            UiNode(
                id = "input",
                resourceId = INPUT_RES,
                role = EDIT_ROLE,
                text = typedText?.takeIf { it.isNotEmpty() },
                pkg = WHATSAPP,
                bounds = UiBounds(0, 2100, 800, 2250),
                editable = true
            ),
            UiNode(
                id = "send",
                resourceId = SEND_RES,
                role = BUTTON_ROLE,
                desc = "Send",
                pkg = WHATSAPP,
                bounds = UiBounds(800, 2100, 1000, 2250),
                clickable = true
            )
        )
        if (typedText.isNullOrEmpty()) {
            nodes.add(
                UiNode(
                    id = "input-hint",
                    role = TEXT_ROLE,
                    text = "Message",
                    pkg = WHATSAPP,
                    bounds = UiBounds(10, 2110, 400, 2240)
                )
            )
        }
        return ScreenTree(packageName = WHATSAPP, nodes = nodes)
    }

    private fun sentScreen(contact: String, typedText: String): ScreenTree = ScreenTree(
        packageName = WHATSAPP,
        nodes = listOf(
            UiNode(
                id = "conversation-title",
                role = TEXT_ROLE,
                text = contact,
                pkg = WHATSAPP,
                bounds = UiBounds(0, 0, 500, 100)
            ),
            UiNode(
                id = "message",
                role = TEXT_ROLE,
                text = typedText,
                pkg = WHATSAPP,
                bounds = UiBounds(100, 500, 800, 600)
            ),
            UiNode(
                id = "sent-status",
                role = TEXT_ROLE,
                text = "Sent",
                pkg = WHATSAPP,
                bounds = UiBounds(100, 600, 300, 650)
            )
        )
    )

    private fun flatten(nodes: List<UiNode>): List<UiNode> =
        nodes.flatMap { node -> listOf(node) + flatten(node.children) }

    private fun requiredNode(screen: ScreenTree, id: String): UiNode =
        flatten(screen.nodes).first { it.id == id }

    private class MemorySkillStorage : SkillStorage {
        private val savedSkills = linkedMapOf<String, SkillScript>()

        override suspend fun saveSkill(skill: SkillScript) {
            savedSkills[skill.id] = skill
        }

        override suspend fun loadAllSkills(): List<SkillScript> = savedSkills.values.toList()

        override suspend fun deleteSkillById(skillId: String) {
            savedSkills.remove(skillId)
        }
    }

    private class FakeScreenReader(initialScreen: ScreenTree) : ScreenReaderProvider {
        var screen: ScreenTree = initialScreen

        override fun isServiceConnected(): Boolean = true

        override fun readScreen(displayId: Int): ScreenTree = screen

        override fun readScreenDiff(sessionId: String, displayId: Int): ScreenDiff = ScreenDiff(
            displayId = displayId,
            fromTimestampMs = screen.timestampMs,
            toTimestampMs = screen.timestampMs,
            packageName = screen.packageName
        )

        override fun findNodeAt(displayId: Int, x: Int, y: Int): UiNode? =
            flatten(screen.nodes).lastOrNull { it.bounds.contains(x, y) }

        override fun findNodeBySelector(displayId: Int, selector: UiSelector): UiNode? =
            flatten(screen.nodes).firstOrNull { node -> matches(node, selector) }

        override suspend fun waitFor(
            displayId: Int,
            text: String?,
            resourceId: String?,
            packageName: String?,
            timeoutMs: Long
        ): ScreenTree = screen

        override fun clearSessionBaseline(sessionId: String) = Unit

        private fun matches(node: UiNode, selector: UiSelector): Boolean {
            selector.resourceId?.let { if (node.resourceId != it) return false }
            selector.contentDesc?.let { if (node.desc != it) return false }
            selector.text?.let { if (node.text != it) return false }
            selector.textContains?.let { needle ->
                if (node.text?.contains(needle) != true) return false
            }
            selector.role?.let { if (node.role != it) return false }
            selector.packageName?.let { if (node.pkg != it) return false }
            return true
        }

        private fun flatten(nodes: List<UiNode>): List<UiNode> =
            nodes.flatMap { node -> listOf(node) + flatten(node.children) }
    }

    private inner class ScriptedExecutor(
        private val screenReader: FakeScreenReader
    ) : ToolExecutor, ApprovalExecutionTracker {
        val requests = mutableListOf<ToolExecutionRequest>()
        val awaitedApprovalIds = mutableListOf<String>()
        var uiBroken = false
        var failReadScreens = false
        var pendingTapApproval = false
        var approvalOutcome: ToolExecutionResult? = null
        private var typedText = ""
        private var currentContact = "Alice"

        override suspend fun awaitApprovalExecution(sessionId: String, approvalId: String, timeoutMs: Long): ToolExecutionResult? {
            awaitedApprovalIds += approvalId
            return approvalOutcome
        }

        override suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResult {
            requests += request
            if (request.toolName == "read_screen") {
                if (failReadScreens) {
                    return ToolExecutionResult(
                        success = false,
                        outputJson = "{\"success\":false}",
                        error = "POLICY_HARD_DENY: protected screen"
                    )
                }
                return ToolExecutionResult(
                    success = true,
                    outputJson = untrustedScreenJson(screenReader.screen)
                )
            }
            if (request.toolName == "tap" && pendingTapApproval) {
                pendingTapApproval = false
                return ToolExecutionResult(
                    success = true,
                    outputJson = "{\"success\":true,\"status\":\"PENDING_APPROVAL\",\"approvalId\":\"approval-1\",\"executed\":false}"
                )
            }
            if ((request.toolName == "tap" || request.toolName == "long_press") &&
                (request.args["x"] == null || request.args["y"] == null)
            ) {
                return ToolExecutionResult(
                    success = false,
                    outputJson = "{}",
                    error = "missing coordinates"
                )
            }

            when (request.toolName) {
                "open_app" -> {
                    typedText = ""
                    currentContact = "Alice"
                    screenReader.screen = whatsAppHomeForExecutor(uiBroken)
                }
                "type_text" -> {
                    typedText = request.args["text"].orEmpty()
                    screenReader.screen = composeScreenForExecutor(currentContact, typedText)
                }
                "tap" -> {
                    val node = request.targetNode
                    when {
                        node?.resourceId?.contains("contact_row") == true -> {
                            currentContact = node.text ?: currentContact
                            screenReader.screen = composeScreenForExecutor(currentContact, null)
                        }
                        node?.desc == "Send" -> {
                            screenReader.screen = sentScreenForExecutor(currentContact, typedText)
                        }
                    }
                }
            }

            return ToolExecutionResult(success = true, outputJson = "{}")
        }

        private fun whatsAppHomeForExecutor(broken: Boolean): ScreenTree =
            whatsAppHome(broken)

        private fun composeScreenForExecutor(contact: String, typedText: String?): ScreenTree =
            composeScreen(contact, typedText)

        private fun sentScreenForExecutor(contact: String, typedText: String): ScreenTree =
            sentScreen(contact, typedText)
    }
}

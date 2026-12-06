package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiNodeMatcherTest {

    @Test
    fun `findNodeAt prefers interactive ancestor over nested non interactive label`() {
        val label = node(
            id = "label",
            text = "Send",
            bounds = bounds(15, 15, 45, 35)
        )
        val button = node(
            id = "button",
            role = "button",
            bounds = bounds(10, 10, 50, 50),
            clickable = true,
            actions = listOf("click"),
            children = listOf(label)
        )
        val background = node(
            id = "background",
            role = "container",
            bounds = bounds(0, 0, 100, 100),
            children = listOf(button)
        )
        val tree = tree(listOf(background))

        val match = UiNodeMatcher.findNodeAt(tree, 20, 20)

        assertEquals("button", match?.id)
    }

    @Test
    fun `findNodeAt chooses deepest smallest interactive node`() {
        val inner = node(
            id = "inner",
            role = "button",
            bounds = bounds(20, 20, 30, 30),
            clickable = true
        )
        val outer = node(
            id = "outer",
            role = "button",
            bounds = bounds(10, 10, 40, 40),
            clickable = true,
            children = listOf(inner)
        )
        val tree = tree(listOf(outer))

        val match = UiNodeMatcher.findNodeAt(tree, 25, 25)

        assertEquals("inner", match?.id)
        assertNull(UiNodeMatcher.findNodeAt(tree, 90, 90))
    }

    @Test
    fun `selector matches full and short resource ids before lower ranked fields`() {
        val lowerRanked = node(
            id = "lowerRanked",
            role = "button",
            text = "Send",
            bounds = bounds(0, 0, 10, 10)
        )
        val resourceMatch = node(
            id = "resourceMatch",
            role = "button",
            resourceId = "com.example:id/send_button",
            text = "Send",
            bounds = bounds(0, 0, 10, 10)
        )
        val tree = tree(listOf(lowerRanked, resourceMatch))

        val shortSelector = UiSelector(resourceId = "send_button", text = "Send")
        val fullSelector = UiSelector(resourceId = "com.example:id/send_button", text = "Send")

        assertEquals("resourceMatch", UiNodeMatcher.findNodeBySelector(tree, shortSelector)?.id)
        assertEquals("resourceMatch", UiNodeMatcher.findNodeBySelector(tree, fullSelector)?.id)
    }

    @Test
    fun `selector ranks exact text above case insensitive text contains`() {
        val partial = node(
            id = "partial",
            text = "Save now",
            bounds = bounds(0, 0, 10, 10)
        )
        val exact = node(
            id = "exact",
            text = "Save",
            bounds = bounds(0, 0, 10, 10)
        )
        val tree = tree(listOf(partial, exact))
        val selector = UiSelector(text = "Save", textContains = "save")

        assertEquals("exact", UiNodeMatcher.findNodeBySelector(tree, selector)?.id)
    }

    @Test
    fun `selector matches exact content description and role only queries`() {
        val target = node(
            id = "target",
            role = "image",
            desc = "More options",
            bounds = bounds(0, 0, 10, 10)
        )
        val tree = tree(listOf(target))

        assertEquals(
            "target",
            UiNodeMatcher.findNodeBySelector(tree, UiSelector(contentDesc = "More options"))?.id
        )
        assertEquals(
            "target",
            UiNodeMatcher.findNodeBySelector(tree, UiSelector(role = "image"))?.id
        )
    }

    @Test
    fun `selector applies package and role filters`() {
        val wrongPackage = node(
            id = "wrongPackage",
            role = "button",
            text = "Pay",
            pkg = "com.other",
            bounds = bounds(0, 0, 10, 10)
        )
        val wrongRole = node(
            id = "wrongRole",
            role = "text",
            text = "Pay",
            pkg = "com.example",
            bounds = bounds(0, 0, 10, 10)
        )
        val target = node(
            id = "target",
            role = "button",
            text = "Pay",
            pkg = "com.example",
            bounds = bounds(0, 0, 10, 10)
        )
        val tree = tree(listOf(wrongPackage, wrongRole, target))
        val selector = UiSelector(text = "Pay", role = "button", packageName = "com.example")

        assertEquals("target", UiNodeMatcher.findNodeBySelector(tree, selector)?.id)
    }

    @Test
    fun `selector uses fallback coordinates when ranked fields do not match`() {
        val target = node(
            id = "target",
            role = "button",
            bounds = bounds(10, 10, 50, 50),
            clickable = true
        )
        val tree = tree(listOf(target))
        val selector = UiSelector(text = "Missing", fallbackX = 20, fallbackY = 20)

        assertEquals("target", UiNodeMatcher.findNodeBySelector(tree, selector)?.id)
    }

    @Test
    fun `wait condition requires all supplied criteria`() {
        val target = node(
            id = "target",
            resourceId = "com.example:id/title",
            text = "Welcome",
            pkg = "com.example",
            bounds = bounds(0, 0, 10, 10)
        )
        val tree = tree(listOf(target))

        assertTrue(
            UiNodeMatcher.matchesWaitCondition(
                tree,
                text = "Welcome",
                resourceId = "title",
                packageName = "com.example"
            )
        )
        assertFalse(UiNodeMatcher.matchesWaitCondition(tree, text = "Wel"))
        assertFalse(UiNodeMatcher.matchesWaitCondition(tree, resourceId = "other"))
        assertFalse(UiNodeMatcher.matchesWaitCondition(tree, packageName = "com.other"))
    }

    @Test
    fun `findNodeAt selects receiving top window before depth or interactivity`() {
        val bottomButton = node(
            id = "bottomButton",
            role = "button",
            bounds = bounds(0, 0, 100, 100),
            clickable = true
        )
        val topLabel = node(
            id = "topLabel",
            text = "Overlay",
            bounds = bounds(0, 0, 100, 100)
        )
        val tree = tree(listOf(topLabel, bottomButton))

        assertEquals("topLabel", UiNodeMatcher.findNodeAt(tree, 20, 20)?.id)
    }

    @Test
    fun `findNodeAt uses window layer ahead of tree order`() {
        val lowButton = node(
            id = "lowButton",
            role = "button",
            bounds = bounds(0, 0, 100, 100),
            clickable = true
        ).copy(windowLayer = 1, windowOrder = 0)
        val highLabel = node(
            id = "highLabel",
            text = "Top overlay",
            bounds = bounds(0, 0, 100, 100)
        ).copy(windowLayer = 10, windowOrder = 1)
        val tree = tree(listOf(lowButton, highLabel))

        assertEquals("highLabel", UiNodeMatcher.findNodeAt(tree, 20, 20)?.id)
    }

    private fun node(
        id: String,
        role: String = "text",
        resourceId: String? = null,
        text: String? = null,
        desc: String? = null,
        pkg: String? = "com.example",
        bounds: UiBounds,
        clickable: Boolean = false,
        actions: List<String> = emptyList(),
        children: List<UiNode> = emptyList()
    ): UiNode = UiNode(
        id = id,
        resourceId = resourceId,
        role = role,
        text = text,
        desc = desc,
        pkg = pkg,
        bounds = bounds,
        actions = actions,
        clickable = clickable,
        children = children
    )

    private fun bounds(left: Int, top: Int, right: Int, bottom: Int): UiBounds =
        UiBounds(left, top, right, bottom)

    private fun tree(nodes: List<UiNode>): ScreenTree = ScreenTree(
        packageName = "com.example",
        nodes = nodes
    )
}

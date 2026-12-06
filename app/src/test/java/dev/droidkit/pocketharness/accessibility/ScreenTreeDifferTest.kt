package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTreeDifferTest {

    @Test
    fun `first diff reports flattened nodes as added`() {
        val differ = ScreenTreeDiffer()
        val child = node("child", text = "Child")
        val root = node("root", children = listOf(child))
        val tree = tree(timestampMs = 100L, nodes = listOf(root))

        val diff = differ.diff("session", tree)

        assertEquals(0L, diff.fromTimestampMs)
        assertEquals(100L, diff.toTimestampMs)
        assertEquals(listOf("root", "child"), diff.added.map { it.id })
        assertTrue(diff.added.all { it.children.isEmpty() })
        assertTrue(diff.removed.isEmpty())
        assertTrue(diff.changed.isEmpty())
        assertEquals(0, diff.unchangedCount)
    }

    @Test
    fun `second diff reports only additions removals and changed fields`() {
        val differ = ScreenTreeDiffer()
        val before = tree(
            timestampMs = 100L,
            nodes = listOf(
                node("unchanged", text = "same"),
                node("changed", text = "old"),
                node("removed", text = "gone")
            )
        )
        val after = tree(
            timestampMs = 250L,
            nodes = listOf(
                node("unchanged", text = "same"),
                node("changed", text = "new"),
                node("added", text = "hello")
            )
        )

        differ.diff("session", before)
        val diff = differ.diff("session", after)

        assertEquals(100L, diff.fromTimestampMs)
        assertEquals(250L, diff.toTimestampMs)
        assertEquals(listOf("added"), diff.added.map { it.id })
        assertEquals(listOf("removed"), diff.removed)
        assertEquals(1, diff.changed.size)
        assertEquals("changed", diff.changed.single().id)
        assertEquals("old -> new", diff.changed.single().changedFields["text"])
        assertEquals(1, diff.unchangedCount)
    }

    @Test
    fun `baselines are isolated by session and display and can be cleared`() {
        val differ = ScreenTreeDiffer()
        val tree = tree(timestampMs = 100L, nodes = listOf(node("node")))

        differ.diff("one", 7, tree)
        val otherSessionDiff = differ.diff("two", 7, tree)
        val otherDisplayDiff = differ.diff("one", 8, tree)

        assertEquals(listOf("node"), otherSessionDiff.added.map { it.id })
        assertEquals(listOf("node"), otherDisplayDiff.added.map { it.id })

        differ.clearSessionBaseline("one")
        val clearedDiff = differ.diff("one", 7, tree)
        val untouchedDiff = differ.diff("two", 7, tree.copy(timestampMs = 101L))

        assertEquals(listOf("node"), clearedDiff.added.map { it.id })
        assertTrue(untouchedDiff.added.isEmpty())
        assertEquals(1, untouchedDiff.unchangedCount)
    }

    private fun node(
        id: String,
        text: String? = null,
        children: List<UiNode> = emptyList()
    ): UiNode = UiNode(
        id = id,
        role = "text",
        text = text,
        bounds = UiBounds(0, 0, 10, 10),
        children = children
    )

    private fun tree(
        timestampMs: Long,
        nodes: List<UiNode>,
        displayId: Int = 0
    ): ScreenTree = ScreenTree(
        displayId = displayId,
        timestampMs = timestampMs,
        packageName = "com.example",
        nodes = nodes
    )
}

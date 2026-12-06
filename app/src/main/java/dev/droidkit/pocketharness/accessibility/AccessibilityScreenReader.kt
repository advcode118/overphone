package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.ScreenDiff
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

class AccessibilityScreenReader(
    private val treeProvider: ((Int) -> ScreenTree)? = null,
    private val differ: ScreenTreeDiffer = ScreenTreeDiffer()
) : ScreenReaderProvider {

    override fun isServiceConnected(): Boolean =
        treeProvider != null || DroidKitAccessibilityService.instance != null

    override fun readScreen(displayId: Int): ScreenTree = capture(displayId)

    override fun readScreenDiff(sessionId: String, displayId: Int): ScreenDiff {
        val tree = capture(displayId)
        return differ.diff(sessionId, displayId, tree)
    }

    override fun findNodeAt(displayId: Int, x: Int, y: Int): UiNode? =
        UiNodeMatcher.findNodeAt(capture(displayId), x, y)

    override fun findNodeBySelector(displayId: Int, selector: UiSelector): UiNode? =
        UiNodeMatcher.findNodeBySelector(capture(displayId), selector)

    override suspend fun waitFor(
        displayId: Int,
        text: String?,
        resourceId: String?,
        packageName: String?,
        timeoutMs: Long
    ): ScreenTree? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)

        while (true) {
            coroutineContext.ensureActive()
            val tree = capture(displayId)
            if (UiNodeMatcher.matchesWaitCondition(tree, text, resourceId, packageName)) {
                return tree
            }

            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0L) return null
            delay(minOf(POLL_INTERVAL_MS, remainingMs))
        }
    }

    override fun clearSessionBaseline(sessionId: String) {
        differ.clearSessionBaseline(sessionId)
    }

    private fun capture(displayId: Int): ScreenTree {
        treeProvider?.let { return it(displayId) }
        return DroidKitAccessibilityService.instance?.captureScreenTree(displayId)
            ?: ScreenTree(displayId = displayId, packageName = null, nodes = emptyList())
    }

    private companion object {
        const val POLL_INTERVAL_MS = 150L
    }
}

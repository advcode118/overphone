package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.ScreenDiff
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiNodeChange
import java.util.concurrent.ConcurrentHashMap

class ScreenTreeDiffer {
    private data class BaselineKey(val sessionId: String, val displayId: Int)

    private val baselines = ConcurrentHashMap<BaselineKey, ScreenTree>()
    private val diffLock = Any()

    fun diff(sessionId: String, tree: ScreenTree): ScreenDiff =
        diff(sessionId, tree.displayId, tree)

    fun diff(sessionId: String, displayId: Int, tree: ScreenTree): ScreenDiff = synchronized(diffLock) {
        val key = BaselineKey(sessionId, displayId)
        val previous = baselines[key]
        val result = computeDiff(previous, tree)
        baselines[key] = tree
        result
    }

    fun computeDiff(previous: ScreenTree?, current: ScreenTree): ScreenDiff {
        val beforeNodes = previous?.let(::flatten).orEmpty()
        val currentNodes = flatten(current)

        val added = currentNodes.keys
            .filter { it !in beforeNodes }
            .mapNotNull { currentNodes[it]?.copy(children = emptyList()) }

        val removed = beforeNodes.keys.filter { it !in currentNodes }

        val changed = mutableListOf<UiNodeChange>()
        var unchangedCount = 0
        for ((id, before) in beforeNodes) {
            val after = currentNodes[id] ?: continue
            val changedFields = changedFields(before, after)
            if (changedFields.isEmpty()) {
                unchangedCount += 1
            } else {
                changed += UiNodeChange(
                    id = id,
                    resourceId = after.resourceId,
                    role = after.role,
                    changedFields = changedFields
                )
            }
        }

        return ScreenDiff(
            displayId = current.displayId,
            fromTimestampMs = previous?.timestampMs ?: 0L,
            toTimestampMs = current.timestampMs,
            packageName = current.packageName,
            added = added,
            removed = removed,
            changed = changed,
            unchangedCount = unchangedCount
        )
    }

    fun clearSessionBaseline(sessionId: String) = synchronized(diffLock) {
        val keys = baselines.keys.filter { it.sessionId == sessionId }
        keys.forEach(baselines::remove)
    }

    fun clearAllBaselines() = synchronized(diffLock) {
        baselines.clear()
    }

    private fun changedFields(before: UiNode, after: UiNode): Map<String, String> {
        val changes = linkedMapOf<String, String>()

        fun compareField(name: String, oldValue: Any?, newValue: Any?) {
            if (oldValue != newValue) {
                changes[name] = "${formatValue(oldValue)} -> ${formatValue(newValue)}"
            }
        }

        compareField("text", before.text, after.text)
        compareField("desc", before.desc, after.desc)
        compareField("bounds", before.bounds, after.bounds)
        compareField("checked", before.checked, after.checked)
        compareField("enabled", before.enabled, after.enabled)
        compareField("focused", before.focused, after.focused)
        compareField("role", before.role, after.role)
        return changes
    }

    private fun formatValue(value: Any?): String = when (value) {
        null -> "null"
        is UiBounds -> "${value.left},${value.top},${value.right},${value.bottom}"
        else -> value.toString()
    }

    companion object {
        fun flatten(tree: ScreenTree): Map<String, UiNode> {
            val flattened = linkedMapOf<String, UiNode>()

            fun visit(node: UiNode) {
                if (!flattened.containsKey(node.id)) {
                    flattened[node.id] = node
                }
                node.children.forEach(::visit)
            }

            tree.nodes.forEach(::visit)
            return flattened
        }
    }
}

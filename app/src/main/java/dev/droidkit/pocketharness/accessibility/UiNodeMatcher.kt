package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector

object UiNodeMatcher {
    private val INTERACTIVE_ACTIONS = setOf(
        "click",
        "long_click",
        "scroll_forward",
        "scroll_backward",
        "set_text"
    )

    private data class Entry(
        val node: UiNode,
        val depth: Int,
        val order: Int,
        val rootIndex: Int,
        val windowLayer: Int?,
        val windowOrder: Int?
    )

    fun findNodeAt(tree: ScreenTree, x: Int, y: Int): UiNode? {
        val candidates = flattenEntries(tree).filter { it.node.bounds.contains(x, y) }
        if (candidates.isEmpty()) return null

        val topWindow = candidates.minWithOrNull(
            compareByDescending<Entry> { it.windowLayer ?: Int.MIN_VALUE }
                .thenBy { it.windowOrder ?: it.rootIndex }
        ) ?: return null
        val topWindowCandidates = candidates.filter {
            it.windowLayer == topWindow.windowLayer &&
                (it.windowOrder ?: it.rootIndex) == (topWindow.windowOrder ?: topWindow.rootIndex)
        }
        val interactive = topWindowCandidates.filter { isInteractive(it.node) }
        val labeled = topWindowCandidates.filter { isLabeled(it.node) }
        val pool = when {
            interactive.isNotEmpty() -> interactive
            labeled.isNotEmpty() -> labeled
            else -> topWindowCandidates
        }

        return pool.minWithOrNull(
            compareByDescending<Entry> { it.depth }
                .thenBy { area(it.node.bounds) }
                .thenBy { it.order }
        )?.node
    }

    fun findNodeBySelector(tree: ScreenTree, selector: UiSelector): UiNode? {
        var entries = flattenEntries(tree)
        selector.packageName?.takeIf { it.isNotBlank() }?.let { wantedPackage ->
            entries = entries.filter { packageMatches(tree, it.node, wantedPackage) }
        }
        if (entries.isEmpty()) return null

        fun roleAllows(node: UiNode): Boolean =
            selector.role == null || node.role.equals(selector.role, ignoreCase = true)

        val roleFiltered = entries.filter { roleAllows(it.node) }

        selector.resourceId?.takeIf { it.isNotBlank() }?.let { wantedResourceId ->
            val exact = roleFiltered.firstOrNull { it.node.resourceId == wantedResourceId }
            if (exact != null) return exact.node

            val normalized = roleFiltered.firstOrNull { resourceIdMatches(it.node, wantedResourceId) }
            if (normalized != null) return normalized.node
        }

        selector.contentDesc?.takeIf { it.isNotBlank() }?.let { wantedDesc ->
            val match = roleFiltered.firstOrNull { it.node.desc == wantedDesc }
            if (match != null) return match.node
        }

        selector.text?.takeIf { it.isNotBlank() }?.let { wantedText ->
            val match = roleFiltered.firstOrNull { it.node.text == wantedText }
            if (match != null) return match.node
        }

        selector.textContains?.takeIf { it.isNotBlank() }?.let { wantedSubstring ->
            val match = roleFiltered.firstOrNull {
                it.node.text?.contains(wantedSubstring, ignoreCase = true) == true
            }
            if (match != null) return match.node
        }

        val hasStrongerSelector = listOf(
            selector.resourceId,
            selector.contentDesc,
            selector.text,
            selector.textContains
        ).any { !it.isNullOrBlank() }

        if (!hasStrongerSelector && selector.role != null) {
            return entries.firstOrNull { it.node.role.equals(selector.role, ignoreCase = true) }?.node
        }

        val fallbackX = selector.fallbackX
        val fallbackY = selector.fallbackY
        if (fallbackX != null && fallbackY != null) {
            return findNodeAt(tree, fallbackX, fallbackY)
        }

        return null
    }

    fun matchesWaitCondition(
        tree: ScreenTree,
        text: String? = null,
        resourceId: String? = null,
        packageName: String? = null
    ): Boolean {
        if (text == null && resourceId == null && packageName == null) {
            return tree.nodes.isNotEmpty()
        }

        return flattenEntries(tree).any { entry ->
            val node = entry.node
            val packageMatches = packageName == null || packageMatches(tree, node, packageName)
            val resourceMatches = resourceId == null || resourceIdMatches(node, resourceId)
            val textMatches = text == null || node.text == text
            packageMatches && resourceMatches && textMatches
        }
    }

    private fun flattenEntries(tree: ScreenTree): List<Entry> {
        val entries = mutableListOf<Entry>()

        fun visit(node: UiNode, depth: Int, rootIndex: Int, root: UiNode) {
            entries += Entry(
                node = node,
                depth = depth,
                order = entries.size,
                rootIndex = rootIndex,
                windowLayer = node.windowLayer ?: root.windowLayer,
                windowOrder = node.windowOrder ?: root.windowOrder
            )
            node.children.forEach { visit(it, depth + 1, rootIndex, root) }
        }

        tree.nodes.forEachIndexed { rootIndex, root -> visit(root, depth = 0, rootIndex, root) }
        return entries
    }

    private fun isInteractive(node: UiNode): Boolean =
        node.clickable ||
            node.editable ||
            node.scrollable ||
            node.actions.any { it in INTERACTIVE_ACTIONS }

    private fun isLabeled(node: UiNode): Boolean =
        !node.text.isNullOrBlank() || !node.desc.isNullOrBlank()

    private fun area(bounds: UiBounds): Long = bounds.width.toLong() * bounds.height.toLong()

    private fun packageMatches(tree: ScreenTree, node: UiNode, packageName: String): Boolean =
        node.pkg == packageName || (node.pkg == null && tree.packageName == packageName)

    private fun resourceIdMatches(node: UiNode, wantedResourceId: String): Boolean {
        val nodeResourceId = node.resourceId ?: return false
        if (nodeResourceId == wantedResourceId) return true

        val nodeShortName = shortResourceId(nodeResourceId)
        val wantedShortName = shortResourceId(wantedResourceId)
        if (nodeShortName != wantedShortName) return false
        if (!wantedResourceId.contains('/')) return true

        val wantedPackage = wantedResourceId.substringBefore(":id/", "")
        if (wantedPackage.isBlank()) return true
        val nodePackage = node.pkg ?: nodeResourceId.substringBefore(":id/", "")
        return nodePackage.isBlank() || nodePackage == wantedPackage
    }

    private fun shortResourceId(resourceId: String): String = resourceId.substringAfterLast('/')
}

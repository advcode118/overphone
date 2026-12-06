package dev.droidkit.pocketharness.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.ScreenWindowInfo
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import java.util.concurrent.ConcurrentHashMap

class DroidKitAccessibilityService : AccessibilityService() {
    private val captureLock = Any()
    private val activityNamesByDisplay = ConcurrentHashMap<Int, String>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val className = event.className?.toString()
            if (!className.isNullOrBlank()) {
                val displayId = event.displayId.takeIf { it >= 0 } ?: 0
                activityNamesByDisplay[displayId] = className
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun captureScreenTree(displayId: Int = 0): ScreenTree = synchronized(captureLock) {
        val timestampMs = System.currentTimeMillis()
        val windows = windowsForDisplay(displayId)
        val roots = mutableListOf<UiNode>()
        val visibleWindows = mutableListOf<ScreenWindowInfo>()
        var unionBounds: Rect? = null
        var firstPackage: String? = null
        var firstApplicationPackage: String? = null
        var activePackage: String? = null

        for ((windowOrder, window) in windows.withIndex()) {
            val windowBounds = Rect()
            try {
                window.getBoundsInScreen(windowBounds)
                unionBounds = unionBounds?.also { it.union(windowBounds) } ?: Rect(windowBounds)
            } catch (_: Exception) {
            }

            val windowTitle = try {
                window.title?.toString()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
            val root = try {
                window.root
            } catch (_: Exception) {
                null
            }
            val windowUiBounds = windowBounds.takeIf { !it.isEmpty }?.let {
                UiBounds(it.left, it.top, it.right, it.bottom)
            }
            if (root == null) {
                visibleWindows += ScreenWindowInfo(
                    title = windowTitle,
                    layer = window.layer,
                    windowId = window.id,
                    order = windowOrder,
                    bounds = windowUiBounds
                )
                continue
            }

            try {
                try {
                    root.refresh()
                } catch (_: Exception) {
                }

                val rootPackage = try {
                    root.packageName?.toString()
                } catch (_: Exception) {
                    null
                }
                if (firstPackage == null) firstPackage = rootPackage
                visibleWindows += ScreenWindowInfo(
                    packageName = rootPackage,
                    title = windowTitle,
                    layer = window.layer,
                    windowId = window.id,
                    order = windowOrder,
                    bounds = windowUiBounds
                )
                if (
                    firstApplicationPackage == null &&
                    rootPackage != null &&
                    window.type == AccessibilityWindowInfo.TYPE_APPLICATION
                ) {
                    firstApplicationPackage = rootPackage
                }
                if (
                    activePackage == null &&
                    rootPackage != null &&
                    window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (window.isActive || window.isFocused)
                ) {
                    activePackage = rootPackage
                }

                roots += convertNode(root, "d$displayId/w${window.id}", depth = 0)
                    .map { it.withWindowMetadata(windowTitle, window.layer, windowOrder) }
            } catch (_: Exception) {
            } finally {
                recycleSafely(root)
            }
        }

        if (roots.isEmpty() && displayId == 0) {
            val fallbackRoot = try {
                rootInActiveWindow
            } catch (_: Exception) {
                null
            }
            if (fallbackRoot != null) {
                try {
                    try {
                        fallbackRoot.refresh()
                    } catch (_: Exception) {
                    }
                    val fallbackPackage = try {
                        fallbackRoot.packageName?.toString()
                    } catch (_: Exception) {
                        null
                    }
                    if (firstPackage == null) firstPackage = fallbackPackage
                    if (visibleWindows.isEmpty()) {
                        visibleWindows += ScreenWindowInfo(packageName = fallbackPackage)
                    }
                    val rootBounds = Rect()
                    try {
                        fallbackRoot.getBoundsInScreen(rootBounds)
                        unionBounds = unionBounds?.also { it.union(rootBounds) } ?: Rect(rootBounds)
                    } catch (_: Exception) {
                    }
                    val windowId = fallbackRoot.windowId.takeIf { it >= 0 } ?: 0
                    roots += convertNode(fallbackRoot, "d0/w$windowId", depth = 0)
                } catch (_: Exception) {
                } finally {
                    recycleSafely(fallbackRoot)
                }
            }
        }

        val rootPackage = activePackage
            ?: firstApplicationPackage
            ?: firstPackage
            ?: roots.firstNotNullOfOrNull { it.pkg }
        val width = unionBounds?.width()?.takeIf { it > 0 } ?: DEFAULT_SCREEN_WIDTH
        val height = unionBounds?.height()?.takeIf { it > 0 } ?: DEFAULT_SCREEN_HEIGHT

        ScreenTree(
            displayId = displayId,
            timestampMs = timestampMs,
            packageName = rootPackage,
            activityName = activityNamesByDisplay[displayId],
            screenWidth = width,
            screenHeight = height,
            nodes = roots,
            visibleWindows = visibleWindows
        )
    }

    private fun windowsForDisplay(displayId: Int): List<AccessibilityWindowInfo> {
        val windowsOnDisplay = try {
            windowsOnAllDisplays.get(displayId)
        } catch (_: Exception) {
            null
        }
        if (!windowsOnDisplay.isNullOrEmpty()) {
            val matchingWindows = windowsOnDisplay.filter { it.displayId == displayId || it.displayId < 0 }
            if (matchingWindows.isNotEmpty()) return sortWindows(matchingWindows)
        }

        if (displayId == 0) {
            val mainWindows = try {
                windows
            } catch (_: Exception) {
                null
            }
            if (!mainWindows.isNullOrEmpty()) {
                return sortWindows(mainWindows.filter { it.displayId == displayId || it.displayId < 0 })
            }
        }

        return emptyList()
    }

    private fun sortWindows(windows: List<AccessibilityWindowInfo>): List<AccessibilityWindowInfo> =
        windows.sortedByDescending { it.layer }

    private data class NodeSnapshot(
        val className: String?,
        val resourceId: String?,
        val packageName: String?,
        val text: String?,
        val desc: String?,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val actions: List<String>,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean?,
        val enabled: Boolean,
        val focused: Boolean,
        val visible: Boolean,
        val childCount: Int
    )

    private fun convertNode(node: AccessibilityNodeInfo, path: String, depth: Int): List<UiNode> {
        if (depth > MAX_DEPTH) return emptyList()
        val snapshot = try {
            snapshotNode(node)
        } catch (_: Exception) {
            return emptyList()
        }

        val childReferences = mutableListOf<Pair<AccessibilityNodeInfo, String>>()
        val siblingCounts = mutableMapOf<String, Int>()
        for (index in 0 until snapshot.childCount) {
            val child = try {
                node.getChild(index)
            } catch (_: Exception) {
                null
            } ?: continue

            val signature = try {
                structuralSignature(child)
            } catch (_: Exception) {
                recycleSafely(child)
                continue
            }
            val occurrence = siblingCounts[signature] ?: 0
            siblingCounts[signature] = occurrence + 1
            childReferences += child to "$path/$signature#$occurrence"
        }

        val children = mutableListOf<UiNode>()
        for ((child, childPath) in childReferences) {
            try {
                children += convertNode(child, childPath, depth + 1)
            } catch (_: Exception) {
            } finally {
                recycleSafely(child)
            }
        }

        val role = roleForClass(snapshot.className)
        val width = snapshot.right - snapshot.left
        val height = snapshot.bottom - snapshot.top
        val hasLabel = snapshot.text != null || snapshot.desc != null
        val hasSemantics = hasLabel ||
            snapshot.resourceId != null ||
            snapshot.actions.isNotEmpty() ||
            snapshot.clickable ||
            snapshot.editable ||
            snapshot.scrollable ||
            snapshot.checked != null ||
            snapshot.focused
        val zeroArea = width <= 0 || height <= 0

        if (!snapshot.visible) return children
        if (zeroArea && !hasSemantics) return children
        if (children.isEmpty() && !hasSemantics) return emptyList()

        return listOf(
            UiNode(
                id = stableNodeId(path),
                resourceId = snapshot.resourceId,
                role = role,
                text = snapshot.text,
                desc = snapshot.desc,
                pkg = snapshot.packageName,
                bounds = UiBounds(snapshot.left, snapshot.top, snapshot.right, snapshot.bottom),
                actions = snapshot.actions,
                clickable = snapshot.clickable,
                editable = snapshot.editable,
                scrollable = snapshot.scrollable,
                checked = snapshot.checked,
                enabled = snapshot.enabled,
                focused = snapshot.focused,
                children = children
            )
        )
    }

    private fun UiNode.withWindowMetadata(title: String?, layer: Int, order: Int): UiNode = copy(
        windowTitle = title,
        windowLayer = layer,
        windowOrder = order,
        children = children.map { it.withWindowMetadata(title, layer, order) }
    )

    private fun snapshotNode(node: AccessibilityNodeInfo): NodeSnapshot {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val actions = try {
            node.actionList.mapNotNull(::shortActionName).distinct()
        } catch (_: Exception) {
            emptyList()
        }
        val clickable = node.isClickable || "click" in actions
        val editable = node.isEditable || "set_text" in actions
        val scrollable = node.isScrollable || "scroll_forward" in actions || "scroll_backward" in actions

        return NodeSnapshot(
            className = node.className?.toString(),
            resourceId = node.viewIdResourceName?.takeIf { it.isNotBlank() },
            packageName = node.packageName?.toString(),
            text = cleanText(node.text),
            desc = cleanText(node.contentDescription),
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            actions = actions,
            clickable = clickable,
            editable = editable,
            scrollable = scrollable,
            checked = if (node.isCheckable) node.isChecked else null,
            enabled = node.isEnabled,
            focused = node.isFocused || node.isAccessibilityFocused,
            visible = node.isVisibleToUser,
            childCount = node.childCount
        )
    }

    private fun shortActionName(action: AccessibilityNodeInfo.AccessibilityAction): String? = when (action.id) {
        AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id -> "click"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK.id -> "long_click"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id -> "scroll_forward"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> "scroll_backward"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT.id -> "set_text"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_FOCUS.id -> "focus"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY.id -> "copy"
        AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.id -> "paste"
        else -> null
    }

    private fun structuralSignature(node: AccessibilityNodeInfo): String {
        val role = roleForClass(node.className?.toString())
        val resourceKey = node.viewIdResourceName
            ?.takeIf { it.isNotBlank() }
            ?: "-"
        return "$role|$resourceKey"
    }

    private fun roleForClass(className: String?): String {
        val simpleName = className
            ?.substringAfterLast('.')
            ?.substringAfterLast('$')
            ?.takeIf { it.isNotBlank() }
            ?: return "node"

        return when {
            simpleName.contains("ImageButton", ignoreCase = true) ||
                simpleName.contains("ImageView", ignoreCase = true) -> "image"
            simpleName.contains("EditText", ignoreCase = true) ||
                simpleName.contains("AutoCompleteTextView", ignoreCase = true) -> "text_field"
            simpleName.contains("CheckBox", ignoreCase = true) -> "checkbox"
            simpleName.contains("Switch", ignoreCase = true) -> "switch"
            simpleName.contains("RecyclerView", ignoreCase = true) ||
                simpleName.contains("ListView", ignoreCase = true) ||
                simpleName.contains("ScrollView", ignoreCase = true) -> "list"
            simpleName.contains("WebView", ignoreCase = true) -> "webview"
            simpleName.contains("Button", ignoreCase = true) -> "button"
            simpleName.contains("TextView", ignoreCase = true) -> "text"
            else -> simpleName
                .replace(CAMEL_CASE_BOUNDARY, "$1_$2")
                .lowercase()
        }
    }

    private fun cleanText(value: CharSequence?): String? {
        val cleaned = value
            ?.toString()
            ?.replace(WHITESPACE, " ")
            ?.trim()
            .orEmpty()
        if (cleaned.isEmpty()) return null
        return if (cleaned.length > MAX_TEXT_LENGTH) cleaned.substring(0, MAX_TEXT_LENGTH) else cleaned
    }

    private fun stableNodeId(path: String): String {
        var hash = FNV_OFFSET_BASIS
        for (char in path) {
            hash = hash.xor(char.code.toLong())
            hash *= FNV_PRIME
        }
        return "n" + java.lang.Long.toHexString(hash).padStart(16, '0')
    }

    private fun recycleSafely(node: AccessibilityNodeInfo) {
        try {
            node.recycle()
        } catch (_: Exception) {
        }
    }

    companion object {
        @Volatile
        var instance: DroidKitAccessibilityService? = null
            private set

        private const val MAX_DEPTH = 40
        private const val MAX_TEXT_LENGTH = 500
        private const val DEFAULT_SCREEN_WIDTH = 1080
        private const val DEFAULT_SCREEN_HEIGHT = 2400
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
        private val WHITESPACE = Regex("\\s+")
        private val CAMEL_CASE_BOUNDARY = Regex("([a-z0-9])([A-Z])")
    }
}

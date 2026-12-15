package com.aura.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class AuraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: AuraAccessibilityService? = null

        fun isRunning(): Boolean = instance != null

        fun performGlobalAction(action: Int): Boolean {
            return instance?.performGlobalActionInternal(action) ?: false
        }

        fun typeText(text: String, autoEnter: Boolean = false): Boolean {
            return instance?.injectText(text, autoEnter) ?: false
        }

        fun findAndClickNodeByText(text: String): Boolean {
            return instance?.clickNodeByText(text) ?: false
        }

        fun findAndClickNodeByDescription(desc: String): Boolean {
            return instance?.clickNodeByDescription(desc) ?: false
        }

        fun findAndClickNodeByViewId(viewId: String): Boolean {
            return instance?.clickNodeByViewId(viewId) ?: false
        }

        fun setTextOnNodeByViewId(viewId: String, text: String): Boolean {
            return instance?.setTextByViewId(viewId, text) ?: false
        }

        fun tapAtRelative(rx: Float, ry: Float): Boolean {
            return instance?.performTapRelative(rx, ry) ?: false
        }

        fun tapVideoResult(position: Int): Boolean {
            return instance?.performTapVideo(position) ?: false
        }

        fun tapWhatsAppFirstChatRow(): Boolean {
            return instance?.performTapWhatsAppFirstRow() ?: false
        }

        fun setTextInTopSearchField(text: String): Boolean {
            return instance?.setTopEditText(text) ?: false
        }

        fun setTextInBottomEditText(text: String): Boolean {
            return instance?.setBottomEditText(text) ?: false
        }

        fun clickTopSearchButton(): Boolean {
            return instance?.performClickTopSearch() ?: false
        }

        fun scrollScreen(direction: String): Boolean {
            return instance?.performScroll(direction) ?: false
        }

        fun clickText(targetText: String): Boolean {
            return instance?.clickByTextOrDesc(targetText) ?: false
        }

        fun readScreenText(): String {
            return instance?.extractScreenText() ?: ""
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo
        info?.flags = info?.flags?.or(
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ) ?: 0
        serviceInfo = info
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun performGlobalActionInternal(action: Int): Boolean {
        return super.performGlobalAction(action)
    }

    // ==================== Gesture Tap Helper ====================

    private fun screenW(): Float = resources.displayMetrics.widthPixels.toFloat()
    private fun screenH(): Float = resources.displayMetrics.heightPixels.toFloat()

    private fun performTap(x: Float, y: Float): Boolean {
        return try {
            val path = Path()
            path.moveTo(x, y)
            val stroke = GestureDescription.StrokeDescription(path, 0, 50)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    private fun performTapRelative(rx: Float, ry: Float): Boolean {
        return performTap(screenW() * rx, screenH() * ry)
    }

    private fun performTapVideo(position: Int): Boolean {
        val yRatio = when (position) {
            1 -> 0.34f
            2 -> 0.68f
            else -> 0.34f
        }
        return performTap(screenW() * 0.5f, screenH() * yRatio)
    }

    private fun performTapWhatsAppFirstRow(): Boolean {
        // x = middle-right of row (avoid left DP/avatar), y = just below search bar
        return performTap(screenW() * 0.55f, screenH() * 0.24f)
    }

    // ==================== Top Search / Bottom EditText Helpers ====================

    private fun performClickTopSearch(): Boolean {
        val root = rootInActiveWindow ?: return false

        // Try known WhatsApp search IDs first
        val byId = listOf(
            "com.whatsapp:id/menuitem_search",
            "com.whatsapp:id/search",
            "com.whatsapp:id/search_bar",
            "com.whatsapp:id/search_input"
        )
        for (id in byId) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) {
                val node = nodes[0]
                val success = clickNode(node)
                node.recycle()
                if (success) return true
            }
        }

        // Try contentDescription "Search"
        val byDesc = findNodeByDescription(root, "Search")
        if (byDesc != null) {
            val success = clickNode(byDesc)
            byDesc.recycle()
            if (success) return true
        }

        // Try text "Search"
        val byText = findNodeByText(root, "Search")
        if (byText != null) {
            val success = clickNode(byText)
            byText.recycle()
            if (success) return true
        }

        // Fallback: tap top-right search icon region
        return performTap(screenW() * 0.88f, screenH() * 0.07f)
    }

    private fun setTopEditText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val maxTop = (screenH() * 0.25f).toInt()
        val node = findTopEditText(root, maxTop)
        if (node != null) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val success = setTextOnNode(node, text)
            node.recycle()
            return success
        }
        return false
    }

    private fun findTopEditText(node: AccessibilityNodeInfo?, maxTop: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)

        if (node.isVisibleToUser &&
            node.isEditable &&
            rect.top < maxTop &&
            rect.bottom > 0
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findTopEditText(child, maxTop)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    private fun setBottomEditText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val minTop = (screenH() * 0.5f).toInt()
        val node = findLowestEditText(root, minTop)
        if (node != null) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val success = setTextOnNode(node, text)
            node.recycle()
            return success
        }
        return false
    }

    private fun findLowestEditText(node: AccessibilityNodeInfo?, minTop: Int): AccessibilityNodeInfo? {
        if (node == null) return null

        var best: AccessibilityNodeInfo? = null
        var bestTop = -1

        fun traverse(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val rect = Rect()
            n.getBoundsInScreen(rect)
            val isEdit = n.isEditable ||
                n.className?.toString() == "android.widget.EditText"

            if (n.isVisibleToUser && isEdit && rect.top > minTop) {
                if (rect.top > bestTop) {
                    best = n
                    bestTop = rect.top
                }
            }

            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                traverse(child)
                child.recycle()
            }
        }

        traverse(node)
        return best
    }

    // ==================== Text Injection ====================

    private fun injectText(text: String, autoEnter: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false

        // 1. Try focused editable
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val success = setTextOnNode(focused, text)
            if (success && autoEnter) pressImeEnter(focused)
            focused.recycle()
            return success
        }

        // 2. Lowest visible EditText on screen (works for closed keyboard / unfocused WhatsApp box)
        val lowest = findLowestEditText(root, 0)
        if (lowest != null) {
            lowest.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            lowest.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val success = setTextOnNode(lowest, text)
            if (success && autoEnter) pressImeEnter(lowest)
            lowest.recycle()
            return success
        }

        // 3. Any editable fallback
        val editable = findEditableNode(root)
        if (editable != null) {
            val success = setTextOnNode(editable, text)
            if (success && autoEnter) pressImeEnter(editable)
            editable.recycle()
            return success
        }

        return false
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun pressImeEnter(node: AccessibilityNodeInfo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
                if (node.actionList.contains(action)) {
                    node.performAction(action.id)
                    return
                }
            }
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {}
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    // ==================== Click Helpers ====================

    private fun clickNodeByText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeByText(root, text)
        if (node != null) {
            val success = clickNode(node)
            node.recycle()
            return success
        }
        return false
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeText = node.text?.toString() ?: ""
        if (nodeText.contains(text, ignoreCase = true) && node.isVisibleToUser) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, text)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    private fun clickNodeByDescription(desc: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeByDescription(root, desc)
        if (node != null) {
            val success = clickNode(node)
            node.recycle()
            return success
        }
        return false
    }

    private fun findNodeByDescription(node: AccessibilityNodeInfo?, desc: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeDesc = node.contentDescription?.toString() ?: ""
        if (nodeDesc.contains(desc, ignoreCase = true) && node.isVisibleToUser) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescription(child, desc)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    private fun clickNodeByViewId(viewId: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
        if (!nodes.isNullOrEmpty()) {
            val node = nodes[0]
            val success = clickNode(node)
            node.recycle()
            return success
        }
        return false
    }

    private fun setTextByViewId(viewId: String, text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
        if (!nodes.isNullOrEmpty()) {
            val node = nodes[0]
            val success = setTextOnNode(node, text)
            node.recycle()
            return success
        }
        return false
    }

    private fun clickByTextOrDesc(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeByTextOrDesc(root, targetText)
        if (node != null) {
            val success = clickNode(node)
            node.recycle()
            return success
        }
        return false
    }

    private fun findNodeByTextOrDesc(
        node: AccessibilityNodeInfo?,
        target: String
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeText = node.text?.toString() ?: ""
        val nodeDesc = node.contentDescription?.toString() ?: ""
        if ((nodeText.contains(target, ignoreCase = true) ||
                nodeDesc.contains(target, ignoreCase = true)) &&
            node.isVisibleToUser
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByTextOrDesc(child, target)
            if (found != null) {
                child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableParent(node)
        if (clickable != null) {
            val success = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            clickable.recycle()
            return success
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findClickableParent(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isClickable) return node
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 3) {
            if (parent.isClickable) return parent
            val next = parent.parent
            if (next != parent) parent.recycle()
            parent = next
            depth++
        }
        return null
    }

    // ==================== Scroll ====================

    private fun performScroll(direction: String): Boolean {
        val width = screenW()
        val height = screenH()
        val centerX = width * 0.5f

        val path = Path()
        val startY: Float
        val endY: Float

        when (direction.lowercase().trim()) {
            "down" -> {
                // Next Short/Reel: swipe UP
                startY = height * 0.78f
                endY = height * 0.22f
            }
            "up" -> {
                // Previous Short/Reel: swipe DOWN
                startY = height * 0.25f
                endY = height * 0.78f
            }
            else -> return false
        }

        path.moveTo(centerX, startY)
        path.lineTo(centerX, endY)

        return try {
            val stroke = GestureDescription.StrokeDescription(path, 0, 300)
            val gesture = GestureDescription.Builder()
                .addStroke(stroke)
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    // ==================== Read Screen ====================

    private fun extractScreenText(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        collectAllText(root, sb)
        return if (sb.length > 2500) sb.substring(0, 2500) else sb.toString().trim()
    }

    private fun collectAllText(node: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (node == null || sb.length >= 2500) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()
            if (!text.isNullOrBlank()) {
                sb.append(text).append(" ")
            }
            if (!desc.isNullOrBlank() && desc != text) {
                sb.append(desc).append(" ")
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAllText(child, sb)
            child.recycle()
            if (sb.length >= 2500) break
        }
    }
}

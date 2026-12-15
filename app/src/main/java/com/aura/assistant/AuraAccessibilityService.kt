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
            return instance?.performGlobalAction(action) ?: false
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

        fun clickFirstChatRow(chatName: String): Boolean {
            return instance?.findAndClickFirstChatRow(chatName) ?: false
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Helper methods are invoked directly by VoiceAssistantService
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ==================== Text Injection ====================

    private fun injectText(text: String, autoEnter: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false

        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val success = setTextOnNode(focused, text)
            if (success && autoEnter) pressImeEnter(focused)
            focused.recycle()
            return success
        }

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
            // Fallback: try click action (often submits search input)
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

    // ==================== WhatsApp Chat Row Selection ====================

    private fun findAndClickFirstChatRow(chatName: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val metrics = resources.displayMetrics
        val minY = 350
        val maxY = metrics.heightPixels
        val row = findFirstChatRow(root, chatName, minY, maxY)
        if (row != null) {
            val success = clickNode(row)
            row.recycle()
            return success
        }
        return false
    }

    private fun findFirstChatRow(
        node: AccessibilityNodeInfo?,
        chatName: String,
        minY: Int,
        maxY: Int
    ): AccessibilityNodeInfo? {
        if (node == null) return null

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val nodeText = node.text?.toString() ?: ""
        val nodeDesc = node.contentDescription?.toString() ?: ""
        val combined = "$nodeText $nodeDesc"

        // Must be below search bar (y > 350), above bottom, visible, and match chatName
        if (node.isVisibleToUser &&
            rect.top > minY &&
            rect.top < maxY &&
            combined.contains(chatName, ignoreCase = true) &&
            !node.isEditable
        ) {
            // Prefer the clickable container (or its immediate clickable parent)
            val clickable = findClickableParent(node)
            if (clickable != null) return clickable
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstChatRow(child, chatName, minY, maxY)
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
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.toFloat()
        val height = metrics.heightPixels.toFloat()
        val centerX = width / 2f

        val path = Path()
        val startY: Float
        val endY: Float

        when (direction.lowercase().trim()) {
            "down" -> {
                startY = height * 0.75f
                endY = height * 0.25f
            }
            "up" -> {
                startY = height * 0.25f
                endY = height * 0.75f
            }
            else -> return false
        }

        path.moveTo(centerX, startY)
        path.lineTo(centerX, endY)

        val stroke = GestureDescription.StrokeDescription(path, 0, 300)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        return dispatchGesture(gesture, null, null)
    }

    // ==================== Read Screen ====================

    private fun extractScreenText(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder()
        collectAllText(root, sb)
        return if (sb.length > 2500) sb.substring(0, 2500) else sb.toString()
    }

    private fun collectAllText(node: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (node == null || sb.length >= 2500) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()
            if (!text.isNullOrBlank()) {
                sb.append(text).append("\n")
            }
            if (!desc.isNullOrBlank() && desc != text) {
                sb.append(desc).append("\n")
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

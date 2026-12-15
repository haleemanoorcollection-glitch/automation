package com.aura.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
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

        fun typeText(text: String): Boolean {
            return instance?.injectText(text) ?: false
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
        // Not used for event-driven automation; helper methods are called directly
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ==================== Helper Methods ====================

    private fun injectText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false

        // Try focused editable node first
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val success = setTextOnNode(focused, text)
            focused.recycle()
            return success
        }

        // Fallback: find any editable node
        val editable = findEditableNode(root)
        if (editable != null) {
            val success = setTextOnNode(editable, text)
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

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        // Try parent
        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable) {
                val success = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                parent.recycle()
                return success
            }
            val next = parent.parent
            parent.recycle()
            parent = next
        }
        return false
    }
}

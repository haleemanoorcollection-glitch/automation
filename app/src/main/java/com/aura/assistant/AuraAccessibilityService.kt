package com.aura.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream

class AuraAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_LOG = "com.aura.assistant.ACTION_UI_LOG"
        const val EXTRA_LOG_MSG = "log_msg"

        @Volatile
        private var instance: AuraAccessibilityService? = null

        fun isRunning(): Boolean = instance != null
        fun testTapCompat() { instance?.testTap() }
        fun getActivePackageName(): String? = try { instance?.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        fun performGlobalAction(action: Int): Boolean = instance?.performGlobalActionInternal(action) ?: false
        fun getScreenTextMap(): Pair<String, Map<Int, AccessibilityNodeInfo>>? = instance?.buildScreenTextMap()
        fun executeClick(id: Int): Boolean = instance?.performDualClick(id) ?: false
        fun executeType(id: Int, text: String, pressEnter: Boolean): Boolean = instance?.performType(id, text, pressEnter) ?: false
        fun executeScroll(direction: String): Boolean = instance?.performScroll(direction) ?: false
        fun executeBack(): Boolean = instance?.performGlobalActionInternal(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
        fun executeHome(): Boolean = instance?.performGlobalActionInternal(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
        fun pasteIntoTopSearchField(text: String): Boolean = instance?.pasteToTopEditText(text) ?: false
        fun tapFirstChatBelowChatsHeading(): Boolean = instance?.tapChatBelowHeading() ?: false
        fun pasteIntoBottomMessageBox(text: String): Boolean = instance?.pasteToBottomEditText(text) ?: false
        fun tapAtRelative(rx: Float, ry: Float): Boolean = instance?.performTapRelative(rx, ry) ?: false
        fun tapVideoResult(position: Int): Boolean = instance?.performTapVideo(position) ?: false
        fun tapWhatsAppFirstChatRow(): Boolean = instance?.performTapWhatsAppFirstRow() ?: false
        fun setTextInTopSearchField(text: String): Boolean = instance?.setTopEditText(text) ?: false
        fun setTextInBottomEditText(text: String): Boolean = instance?.setBottomEditText(text) ?: false
        fun clickTopSearchButton(): Boolean = instance?.performClickTopSearch() ?: false
        fun typeText(text: String, autoEnter: Boolean = false): Boolean = instance?.injectText(text, autoEnter) ?: false
        fun clickText(targetText: String): Boolean = instance?.clickByTextOrDesc(targetText) ?: false
        fun readScreenText(): String = instance?.extractScreenText() ?: ""
        fun captureScreenJpegBase64(): String? = instance?.takeScreenshotBase64()
        fun swipeNextReel(): Boolean = instance?.performSwipeNextReel() ?: false

        // NEW: refresh bubble visibility
        fun refreshFloatingBubble() {
            instance?.let { svc ->
                val enabled = svc.getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                    .getBoolean("floating_bubble_enabled", false)
                if (!enabled) {
                    svc.hideBubble()
                    return
                }
                val pkg = svc.getActivePackageName()
                val insideAura = (pkg == "com.aura.assistant")
                if (insideAura) svc.hideBubble() else if (VoiceAssistantService.isRunning) svc.showBubble() else svc.hideBubble()
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var floatingBubble: View? = null
    private var floatingExpanded = false
    private var windowManager: WindowManager? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo
        info?.flags = info?.flags?.or(
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        ) ?: 0
        serviceInfo = info
        uiLog("Accessibility Service Connected")
        setupFloatingBubble()
        refreshFloatingBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: ""
            val insideAura = (pkg == "com.aura.assistant")
            val enabled = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getBoolean("floating_bubble_enabled", false)
            if (!enabled) { hideBubble(); return }
            if (insideAura) hideBubble() else if (VoiceAssistantService.isRunning) showBubble() else hideBubble()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        removeFloatingBubble()
        instance = null
        super.onDestroy()
    }

    private fun performGlobalActionInternal(action: Int): Boolean = super.performGlobalAction(action)

    private fun uiLog(message: String) {
        try {
            val intent = Intent(ACTION_LOG).apply {
                setPackage(packageName)
                putExtra(EXTRA_LOG_MSG, "[A11y] $message")
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    // ==================== Floating Aura Bubble ====================

    private fun setupFloatingBubble() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    private fun showBubble() {
        if (floatingBubble != null) return
        val enabled = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            .getBoolean("floating_bubble_enabled", false)
        if (!enabled) return
        if (!android.provider.Settings.canDrawOverlays(this)) return

        val bubble = FrameLayout(this).apply {
            val tv = TextView(this@AuraAccessibilityService).apply {
                text = "Aura"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                setPadding(24, 16, 24, 16)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.parseColor("#8B5CF6"))
                }
            }
            addView(tv)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = 20
            y = 120
        }
        bubble.setOnClickListener { expandBubble() }
        windowManager?.addView(bubble, params)
        floatingBubble = bubble
    }

    private fun expandBubble() {
        floatingExpanded = !floatingExpanded
        uiLog("Floating bubble ${if (floatingExpanded) "expanded" else "collapsed"}")
    }

    private fun hideBubble() {
        try { floatingBubble?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        floatingBubble = null
    }

    private fun removeFloatingBubble() {
        hideBubble()
    }

    // ==================== Screenshot ====================

    private fun takeScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        var result: String? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        screenshot.hardwareBuffer.close()
                        if (hw != null) {
                            val soft = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle()
                            val scale = 720f / soft.width.toFloat()
                            val resized = Bitmap.createScaledBitmap(soft, 720, (soft.height * scale).toInt(), true); soft.recycle()
                            val baos = ByteArrayOutputStream(); resized.compress(Bitmap.CompressFormat.JPEG, 60, baos); resized.recycle()
                            result = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        }
                    } catch (_: Exception) {}
                    latch.countDown()
                }
                override fun onFailure(errorCode: Int) { latch.countDown() }
            })
            latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {}
        return result
    }

    // ==================== Clipboard / WhatsApp / Scroll ====================

    private fun setClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("aura_text", text))
        } catch (_: Exception) {}
    }

    private fun pasteToTopEditText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findTopEditText(root, (screenH() * 0.25f).toInt()) ?: return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        setClipboard(text)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        node.recycle(); return true
    }

    private fun tapChatBelowHeading(): Boolean {
        val root = rootInActiveWindow ?: return false
        var heading = findHeadingNode(root, "chats")
        if (heading == null) heading = findHeadingNode(root, "people")
        if (heading == null) heading = findHeadingNode(root, "contacts")
        if (heading != null) {
            val rect = Rect(); heading.getBoundsInScreen(rect); heading.recycle()
            return performTap(screenW() * 0.55f, rect.bottom + 90f)
        }
        return performTap(screenW() * 0.55f, screenH() * 0.24f)
    }

    private fun findHeadingNode(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if ((node.text?.toString() ?: "").trim().equals(target, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findHeadingNode(child, target)
            if (found != null) { child.recycle(); return found }
            child.recycle()
        }
        return null
    }

    private fun pasteToBottomEditText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findLowestEditText(root, (screenH() * 0.5f).toInt()) ?: return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        setClipboard(text)
        if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        node.recycle(); return true
    }

    private fun buildScreenTextMap(): Pair<String, Map<Int, AccessibilityNodeInfo>>? {
        val root = rootInActiveWindow ?: return null
        val map = linkedMapOf<Int, AccessibilityNodeInfo>()
        val sb = StringBuilder()
        sb.append("ActiveApp: ").append(root.packageName?.toString() ?: "unknown").append("\n")
        collectNodes(root, map, sb, 1, 45)
        return Pair(sb.toString(), map)
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        map: MutableMap<Int, AccessibilityNodeInfo>,
        sb: StringBuilder,
        startId: Int,
        maxNodes: Int
    ): Int {
        if (node == null || map.size >= maxNodes) return startId
        val rect = Rect(); node.getBoundsInScreen(rect)
        val w = rect.width(); val h = rect.height()
        val label = (node.text?.toString() ?: "").ifBlank { node.contentDescription?.toString() ?: "" }
        val isEditable = node.isEditable || node.className?.toString() == "android.widget.EditText"
        val isClickable = node.isClickable
        var id = startId
        if (node.isVisibleToUser && w > 20 && h > 20 && (label.isNotBlank() || isClickable || isEditable) && map.size < maxNodes) {
            val myId = id; id++
            map[myId] = AccessibilityNodeInfo.obtain(node)
            val cls = (node.className?.toString() ?: "View").substringAfterLast(".")
            sb.append("[$myId] $cls | Label: \"${label.replace("\"", "'")}\" | Editable: $isEditable | Clickable: $isClickable | Size: ${w}x${h} | Pos: (${rect.centerX()}, ${rect.centerY()})\n")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            id = collectNodes(child, map, sb, id, maxNodes); child.recycle()
            if (map.size >= maxNodes) break
        }
        return id
    }

    private fun performDualClick(id: Int): Boolean {
        val map = buildScreenTextMap()?.second ?: return false
        val node = map[id] ?: return false
        val rect = Rect(); node.getBoundsInScreen(rect)
        var success = false
        val clickable = findClickableAncestor(node, 3)
        if (clickable != null) success = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        performTap(rect.exactCenterX(), rect.exactCenterY())
        node.recycle(); return success || true
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int): AccessibilityNodeInfo? {
        if (node.isClickable) return node
        var parent = node.parent; var depth = 0
        while (parent != null && depth < maxDepth) {
            if (parent.isClickable) return parent
            val next = parent.parent; if (next != parent) parent.recycle(); parent = next; depth++
        }
        return null
    }

    private fun performType(id: Int, text: String, pressEnter: Boolean): Boolean {
        val map = buildScreenTextMap()?.second ?: return false
        var target: AccessibilityNodeInfo? = null
        val node = map[id]
        if (node != null && (node.isEditable || node.className?.toString() == "android.widget.EditText")) target = node
        if (target == null) target = findLowestEditText(rootInActiveWindow, 0)
        if (target == null) return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && pressEnter) pressImeEnter(target)
        target.recycle(); return ok
    }

    private fun pressImeEnter(node: AccessibilityNodeInfo) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val action = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
                if (node.actionList.contains(action)) { node.performAction(action.id); return }
            }
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {}
    }

    private fun performScroll(direction: String): Boolean {
        val width = screenW(); val height = screenH(); val cx = width * 0.5f
        val path = Path()
        val startY: Float; val endY: Float
        when (direction.lowercase().trim()) {
            "down" -> { startY = height * 0.60f; endY = height * 0.38f }
            "up" -> { startY = height * 0.38f; endY = height * 0.60f }
            else -> return false
        }
        path.moveTo(cx, startY); path.lineTo(cx, endY)
        return dispatchGestureOnMain(path, 220, "scroll_$direction")
    }

    private fun performSwipeNextReel(): Boolean {
        val width = screenW(); val height = screenH(); val cx = width * 0.5f
        val path = Path()
        path.moveTo(cx, height * 0.78f)
        path.lineTo(cx, height * 0.22f)
        return dispatchGestureOnMain(path, 180, "swipe_next_reel")
    }

    private fun screenW(): Float = resources.displayMetrics.widthPixels.toFloat()
    private fun screenH(): Float = resources.displayMetrics.heightPixels.toFloat()

    private fun performTap(x: Float, y: Float): Boolean {
        val path = Path(); path.moveTo(x, y)
        return dispatchGestureOnMain(path, 50, "tap(${x.toInt()},${y.toInt()})")
    }

    private fun dispatchGestureOnMain(path: Path, durationMs: Long, label: String): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { uiLog("Gesture COMPLETED: $label") }
                    override fun onCancelled(gestureDescription: GestureDescription?) { uiLog("Gesture CANCELLED: $label") }
                }, null)
                uiLog("dispatchGesture($label) returned=$dispatched")
            } catch (e: Exception) { uiLog("dispatchGesture error: ${e.message}") }
        }
        return true
    }

    private fun performTapRelative(rx: Float, ry: Float): Boolean = performTap(screenW() * rx, screenH() * ry)
    private fun performTapVideo(position: Int): Boolean = performTap(screenW() * 0.5f, screenH() * (if (position == 2) 0.68f else 0.34f))
    private fun performTapWhatsAppFirstRow(): Boolean = tapChatBelowHeading()

    fun testTap() { performTap(screenW() / 2f, screenH() / 2f) }

    private fun performClickTopSearch(): Boolean {
        val root = rootInActiveWindow ?: return false
        for (id in listOf("com.whatsapp:id/menuitem_search", "com.whatsapp:id/search", "com.whatsapp:id/search_bar", "com.whatsapp:id/search_input")) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) { val n = nodes[0]; val ok = clickNode(n); n.recycle(); if (ok) return true }
        }
        val byDesc = findNodeByDescription(root, "Search")
        if (byDesc != null) { val ok = clickNode(byDesc); byDesc.recycle(); if (ok) return true }
        val byText = findNodeByText(root, "Search")
        if (byText != null) { val ok = clickNode(byText); byText.recycle(); if (ok) return true }
        return performTap(screenW() * 0.88f, screenH() * 0.07f)
    }

    private fun setTopEditText(text: String): Boolean {
        val node = findTopEditText(rootInActiveWindow, (screenH() * 0.25f).toInt()) ?: return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val ok = setTextOnNode(node, text); node.recycle(); return ok
    }

    private fun findTopEditText(node: AccessibilityNodeInfo?, maxTop: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val rect = Rect(); node.getBoundsInScreen(rect)
        if (node.isVisibleToUser && node.isEditable && rect.top < maxTop && rect.bottom > 0) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findTopEditText(child, maxTop); if (found != null) { child.recycle(); return found }; child.recycle()
        }
        return null
    }

    private fun setBottomEditText(text: String): Boolean {
        val node = findLowestEditText(rootInActiveWindow, (screenH() * 0.5f).toInt()) ?: return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val ok = setTextOnNode(node, text); node.recycle(); return ok
    }

    private fun findLowestEditText(node: AccessibilityNodeInfo?, minTop: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        var best: AccessibilityNodeInfo? = null; var bestTop = -1
        fun traverse(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val rect = Rect(); n.getBoundsInScreen(rect)
            val isEdit = n.isEditable || n.className?.toString() == "android.widget.EditText"
            if (n.isVisibleToUser && isEdit && rect.top > minTop && rect.top > bestTop) { best = n; bestTop = rect.top }
            for (i in 0 until n.childCount) { val child = n.getChild(i) ?: continue; traverse(child); child.recycle() }
        }
        traverse(node); return best
    }

    private fun injectText(text: String, autoEnter: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val ok = setTextOnNode(focused, text); if (ok && autoEnter) pressImeEnter(focused); focused.recycle(); return ok
        }
        val lowest = findLowestEditText(root, 0)
        if (lowest != null) {
            lowest.performAction(AccessibilityNodeInfo.ACTION_FOCUS); lowest.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val ok = setTextOnNode(lowest, text); if (ok && autoEnter) pressImeEnter(lowest); lowest.recycle(); return ok
        }
        val editable = findEditableNode(root)
        if (editable != null) { val ok = setTextOnNode(editable, text); if (ok && autoEnter) pressImeEnter(editable); editable.recycle(); return ok }
        return false
    }

    private fun setTextOnNode(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child); if (found != null) { child.recycle(); return found }; child.recycle()
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        val c = findClickableAncestor(node, 3)
        return if (c != null) c.performAction(AccessibilityNodeInfo.ACTION_CLICK) else node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if ((node.text?.toString() ?: "").contains(text, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, text); if (found != null) { child.recycle(); return found }; child.recycle()
        }
        return null
    }

    private fun findNodeByDescription(node: AccessibilityNodeInfo?, desc: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if ((node.contentDescription?.toString() ?: "").contains(desc, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescription(child, desc); if (found != null) { child.recycle(); return found }; child.recycle()
        }
        return null
    }

    private fun clickByTextOrDesc(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNodeByTextOrDesc(root, targetText) ?: return false
        val ok = clickNode(node); node.recycle(); return ok
    }

    private fun findNodeByTextOrDesc(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val t = node.text?.toString() ?: ""; val d = node.contentDescription?.toString() ?: ""
        if ((t.contains(target, ignoreCase = true) || d.contains(target, ignoreCase = true)) && node.isVisibleToUser) {
            val pkg = rootInActiveWindow?.packageName?.toString() ?: ""
            if (pkg == "com.android.chrome") {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.top < 320) {
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        val found = findNodeByTextOrDesc(child, target)
                        if (found != null) { child.recycle(); return found }
                        child.recycle()
                    }
                    return null
                }
            }
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByTextOrDesc(child, target); if (found != null) { child.recycle(); return found }; child.recycle()
        }
        return null
    }

    private fun extractScreenText(): String {
        val root = rootInActiveWindow ?: return ""
        val sb = StringBuilder(); collectAllText(root, sb)
        return if (sb.length > 2500) sb.substring(0, 2500) else sb.toString().trim()
    }

    private fun collectAllText(node: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (node == null || sb.length >= 2500) return
        if (node.isVisibleToUser) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { sb.append(it).append(" ") }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() && it != node.text?.toString() }?.let { sb.append(it).append(" ") }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAllText(child, sb); child.recycle(); if (sb.length >= 2500) break
        }
    }
}

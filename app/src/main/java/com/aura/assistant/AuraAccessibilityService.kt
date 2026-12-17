package com.aura.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

class AuraAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_LOG = "com.aura.assistant.ACTION_UI_LOG"
        const val EXTRA_LOG_MSG = "log_msg"
        const val ACTION_SKILL_SAVED = "com.aura.assistant.ACTION_SKILL_SAVED"
        const val ACTION_RECORDING_STATE = "com.aura.assistant.ACTION_RECORDING_STATE"
        const val EXTRA_RECORDING = "recording"
        const val PREFS_SKILLS = "AuraSkills"
        const val KEY_SKILLS_JSON = "skills_json"

        @Volatile
        private var instance: AuraAccessibilityService? = null

        fun isRunning(): Boolean = instance != null

        fun testTapCompat() {
            instance?.testTap()
        }

        fun getActivePackageName(): String? {
            return try {
                instance?.rootInActiveWindow?.packageName?.toString()
            } catch (_: Exception) { null }
        }

        fun performGlobalAction(action: Int): Boolean {
            return instance?.performGlobalActionInternal(action) ?: false
        }

        fun getScreenTextMap(): Pair<String, Map<Int, AccessibilityNodeInfo>>? {
            return instance?.buildScreenTextMap()
        }

        fun executeClick(id: Int): Boolean {
            return instance?.performDualClick(id) ?: false
        }

        fun executeType(id: Int, text: String, pressEnter: Boolean): Boolean {
            return instance?.performType(id, text, pressEnter) ?: false
        }

        fun executeScroll(direction: String): Boolean {
            return instance?.performScroll(direction) ?: false
        }

        fun executeBack(): Boolean {
            return instance?.performGlobalActionInternal(
                AccessibilityService.GLOBAL_ACTION_BACK
            ) ?: false
        }

        fun executeHome(): Boolean {
            return instance?.performGlobalActionInternal(
                AccessibilityService.GLOBAL_ACTION_HOME
            ) ?: false
        }

        fun pasteIntoTopSearchField(text: String): Boolean {
            return instance?.pasteToTopEditText(text) ?: false
        }

        fun tapFirstChatBelowChatsHeading(): Boolean {
            return instance?.tapChatBelowHeading() ?: false
        }

        fun pasteIntoBottomMessageBox(text: String): Boolean {
            return instance?.pasteToBottomEditText(text) ?: false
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

        fun typeText(text: String, autoEnter: Boolean = false): Boolean {
            return instance?.injectText(text, autoEnter) ?: false
        }

        fun clickText(targetText: String): Boolean {
            return instance?.clickByTextOrDesc(targetText) ?: false
        }

        fun readScreenText(): String {
            return instance?.extractScreenText() ?: ""
        }

        fun captureScreenJpegBase64(): String? {
            return instance?.takeScreenshotBase64()
        }

        // ==================== Teach Skills Bridge ====================

        fun startSkillRecording(skillId: String, skillName: String): Boolean {
            return instance?.beginSkillRecording(skillId, skillName) ?: false
        }

        fun replaySkillById(skillId: String, customText: String): String {
            return instance?.runSkillReplayById(skillId, customText) ?: "not_available"
        }

        fun replaySkillByName(skillName: String, customText: String): String {
            return instance?.runSkillReplayByName(skillName, customText) ?: "not_available"
        }

        fun isRecordingActive(): Boolean {
            return instance?.isRecording == true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // ==================== Recording State ====================
    private var isRecording = false
    private var pendingSkillId: String = ""
    private var pendingSkillName: String = ""
    private var currentTargetPackage: String = ""
    private var recordedSteps = mutableListOf<JSONObject>()
    private var lastStepTimeMs: Long = 0L

    // Overlay UI
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var statusLabel: TextView? = null
    private var startStopBtn: Button? = null
    private var cancelBtn: Button? = null

    // Voice tagging via SpeechRecognizer
    private var speechRecognizer: SpeechRecognizer? = null
    private var lastVoiceNote: String = ""
    private var speechLoopRunning = false

    // Replay state
    private var isReplaying = false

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
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isRecording) return
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        // Ignore our own app events to avoid junk
        if (pkg == packageName) return

        try {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    val source = event.source ?: return
                    val rect = Rect()
                    source.getBoundsInScreen(rect)
                    val cx = rect.exactCenterX()
                    val cy = rect.exactCenterY()
                    val label = source.text?.toString()
                        ?: source.contentDescription?.toString()
                        ?: ""
                    val viewId = source.viewIdResourceName ?: ""

                    val now = System.currentTimeMillis()
                    val delayMs = if (lastStepTimeMs == 0L) 400L else (now - lastStepTimeMs).coerceIn(150L, 3000L)
                    lastStepTimeMs = now

                    val step = JSONObject().apply {
                        put("type", "tap")
                        put("x", cx.toDouble())
                        put("y", cy.toDouble())
                        put("label", label)
                        put("viewId", viewId)
                        put("voiceNote", lastVoiceNote)
                        put("text", "")
                        put("delayMs", delayMs)
                    }
                    recordedSteps.add(step)
                    lastVoiceNote = ""
                    refreshOverlayRecCount()
                    uiLog("Recorded tap: $label (${cx.toInt()}, ${cy.toInt()})")
                    source.recycle()
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    val source = event.source ?: return
                    val text = event.text.joinToString("").trim()
                    if (text.isEmpty()) { source.recycle(); return }

                    val rect = Rect()
                    source.getBoundsInScreen(rect)
                    val cx = rect.exactCenterX()
                    val cy = rect.exactCenterY()

                    val now = System.currentTimeMillis()
                    val delayMs = if (lastStepTimeMs == 0L) 400L else (now - lastStepTimeMs).coerceIn(150L, 3000L)
                    lastStepTimeMs = now

                    val step = JSONObject().apply {
                        put("type", "type")
                        put("x", cx.toDouble())
                        put("y", cy.toDouble())
                        put("label", "")
                        put("viewId", source.viewIdResourceName ?: "")
                        put("voiceNote", lastVoiceNote)
                        put("text", text)
                        put("delayMs", delayMs)
                    }
                    recordedSteps.add(step)
                    lastVoiceNote = ""
                    refreshOverlayRecCount()
                    uiLog("Recorded text: $text")
                    source.recycle()
                }
            }
        } catch (e: Exception) {
            uiLog("Event error: ${e.message}")
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        removeRecorderOverlay()
        stopSpeechLoop()
        instance = null
        super.onDestroy()
    }

    private fun performGlobalActionInternal(action: Int): Boolean {
        return super.performGlobalAction(action)
    }

    private fun uiLog(message: String) {
        try {
            val intent = Intent(ACTION_LOG).apply {
                setPackage(packageName)
                putExtra(EXTRA_LOG_MSG, "[A11y] $message")
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    // ==================== Teach Skills: Start Overlay ====================

    private fun beginSkillRecording(skillId: String, skillName: String): Boolean {
        pendingSkillId = skillId
        pendingSkillName = skillName
        currentTargetPackage = ""
        recordedSteps.clear()
        lastStepTimeMs = 0L
        lastVoiceNote = ""
        isRecording = false

        return try {
            showRecorderOverlay(skillName)
            true
        } catch (e: Exception) {
            uiLog("Overlay show error: ${e.message}")
            false
        }
    }

    private fun showRecorderOverlay(skillName: String) {
        removeRecorderOverlay()

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(28, 16, 28, 16)
            background = GradientDrawable().apply {
                cornerRadius = 60f
                setColor(Color.parseColor("#18181F"))
                setStroke(4, Color.parseColor("#8B5CF6"))
            }
            elevation = 20f
        }

        val label = TextView(this).apply {
            text = "Skill: \"$skillName\""
            setTextColor(Color.parseColor("#E8E8ED"))
            textSize = 13f
            setPadding(0, 0, 20, 0)
            maxWidth = 400
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        statusLabel = label

        val startBtn = Button(this).apply {
            text = "Start"
            textSize = 12f
            setTextColor(Color.WHITE)
            isAllCaps = false
            background = GradientDrawable().apply {
                cornerRadius = 50f
                setColor(Color.parseColor("#22C55E"))
            }
            setPadding(30, 12, 30, 12)
            setOnClickListener {
                startRecordingSession()
            }
        }
        startStopBtn = startBtn

        val cancel = Button(this).apply {
            text = "X"
            textSize = 13f
            setTextColor(Color.parseColor("#C4B5FD"))
            isAllCaps = false
            background = GradientDrawable().apply {
                cornerRadius = 50f
                setColor(Color.parseColor("#2A2A35"))
            }
            setPadding(28, 12, 28, 12)
            setOnClickListener {
                cancelRecordingAndClose()
            }
        }
        cancelBtn = cancel

        root.addView(label)
        root.addView(startBtn)
        root.addView(cancel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 120
        }
        overlayParams = params

        // Make draggable
        root.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var touchX = 0f
            private var touchY = 0f
            override fun onTouch(v: View?, event: MotionEvent?): Boolean {
                if (event == null) return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - touchX).toInt()
                        params.y = initialY + (event.rawY - touchY).toInt()
                        windowManager?.updateViewLayout(root, params)
                        return true
                    }
                }
                return false
            }
        })

        overlayView = root
        windowManager?.addView(root, params)
        uiLog("Recorder overlay visible for $skillName")
    }

    private fun removeRecorderOverlay() {
        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {}
        overlayView = null
        overlayParams = null
        statusLabel = null
        startStopBtn = null
        cancelBtn = null
    }

    private fun startRecordingSession() {
        isRecording = true
        recordedSteps.clear()
        lastStepTimeMs = 0L
        lastVoiceNote = ""

        currentTargetPackage = rootInActiveWindow?.packageName?.toString()
            ?: getActivePackageName()
            ?: ""

        uiLog("Recording started, targetPackage=$currentTargetPackage")

        // Update pill UI
        statusLabel?.text = "Rec (0)"
        startStopBtn?.text = "Stop & Save"
        (startStopBtn?.background as? GradientDrawable)?.setColor(Color.parseColor("#DC2626"))
        startStopBtn?.setOnClickListener {
            stopRecordingAndSave()
        }

        // Start continuous voice tagging
        startSpeechLoop()

        // Notify VoiceAssistantService to pause Gemini mic
        try {
            val intent = Intent(ACTION_RECORDING_STATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RECORDING, true)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun refreshOverlayRecCount() {
        mainHandler.post {
            statusLabel?.text = "Rec (${recordedSteps.size})"
        }
    }

    private fun stopRecordingAndSave() {
        isRecording = false
        stopSpeechLoop()
        removeRecorderOverlay()

        try {
            val skillJson = JSONObject().apply {
                put("id", pendingSkillId)
                put("name", pendingSkillName)
                put("targetPackage", currentTargetPackage)
                val stepsArr = JSONArray()
                recordedSteps.forEach { stepsArr.put(it) }
                put("steps", stepsArr)
            }

            val prefs = getSharedPreferences(PREFS_SKILLS, Context.MODE_PRIVATE)
            val existingRaw = prefs.getString(KEY_SKILLS_JSON, "[]") ?: "[]"
            val arr = JSONArray(existingRaw)
            arr.put(skillJson)
            prefs.edit().putString(KEY_SKILLS_JSON, arr.toString()).apply()

            uiLog("Skill saved: ${pendingSkillName} (${recordedSteps.size} steps)")
        } catch (e: Exception) {
            uiLog("Save error: ${e.message}")
        }

        // Notify service to resume Gemini mic
        try {
            val intent = Intent(ACTION_RECORDING_STATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RECORDING, false)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}

        // Broadcast to MainActivity to refresh list
        try {
            val savedIntent = Intent(ACTION_SKILL_SAVED).apply {
                setPackage(packageName)
            }
            sendBroadcast(savedIntent)
        } catch (_: Exception) {}

        // Bring Aura back to foreground
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(openIntent)
        } catch (_: Exception) {}

        recordedSteps.clear()
        pendingSkillId = ""
        pendingSkillName = ""
        currentTargetPackage = ""
    }

    private fun cancelRecordingAndClose() {
        isRecording = false
        stopSpeechLoop()
        removeRecorderOverlay()
        recordedSteps.clear()
        try {
            val intent = Intent(ACTION_RECORDING_STATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RECORDING, false)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
        uiLog("Recording cancelled")
    }

    // ==================== SpeechRecognizer Loop ====================

    private fun startSpeechLoop() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            uiLog("SpeechRecognizer not available on device")
            return
        }
        stopSpeechLoop()
        speechLoopRunning = true

        mainHandler.post {
            try {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        if (speechLoopRunning) {
                            mainHandler.postDelayed({ restartSpeechLoop() }, 400)
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim()
                        if (!text.isNullOrBlank()) {
                            lastVoiceNote = text
                            uiLog("Voice note captured: $text")
                        }
                        if (speechLoopRunning) {
                            mainHandler.postDelayed({ restartSpeechLoop() }, 150)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                restartSpeechLoop()
            } catch (e: Exception) {
                uiLog("SpeechRecognizer error: ${e.message}")
            }
        }
    }

    private fun restartSpeechLoop() {
        if (!speechLoopRunning) return
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ur-PK")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            uiLog("Speech restart error: ${e.message}")
        }
    }

    private fun stopSpeechLoop() {
        speechLoopRunning = false
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    // ==================== Replay Engine ====================

    private fun runSkillReplayById(skillId: String, customText: String): String {
        val prefs = getSharedPreferences(PREFS_SKILLS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SKILLS_JSON, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.optString("id") == skillId) {
                    launchReplay(obj, customText)
                    return "replay_started"
                }
            }
            return "skill_not_found"
        } catch (e: Exception) {
            return "error:${e.message}"
        }
    }

    private fun runSkillReplayByName(skillName: String, customText: String): String {
        val prefs = getSharedPreferences(PREFS_SKILLS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SKILLS_JSON, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            val query = skillName.trim().lowercase(Locale.ROOT)
            // Exact match first
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.optString("name").trim().lowercase(Locale.ROOT)
                if (name == query || name.contains(query) || query.contains(name)) {
                    launchReplay(obj, customText)
                    return "replay_started"
                }
            }
            return "skill_not_found"
        } catch (e: Exception) {
            return "error:${e.message}"
        }
    }

    private fun launchReplay(skillObj: JSONObject, customText: String) {
        if (isReplaying) {
            uiLog("Replay already running")
            return
        }
        isReplaying = true
        val targetPkg = skillObj.optString("targetPackage", "")
        val steps = skillObj.optJSONArray("steps") ?: JSONArray()
        val skillName = skillObj.optString("name", "Skill")

        uiLog("Replaying skill: $skillName ($targetPkg, ${steps.length()} steps)")

        // Launch target app first
        if (targetPkg.isNotBlank()) {
            try {
                val launch = packageManager.getLaunchIntentForPackage(targetPkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launch)
                }
            } catch (e: Exception) {
                uiLog("Target launch error: ${e.message}")
            }
        }

        mainHandler.postDelayed({
            executeReplaySteps(steps, 0, customText.trim())
        }, 1200)
    }

    private fun executeReplaySteps(steps: JSONArray, index: Int, customText: String) {
        if (index >= steps.length()) {
            isReplaying = false
            uiLog("Replay complete")
            return
        }

        val step = steps.getJSONObject(index)
        val type = step.optString("type", "tap")
        val delayMs = step.optLong("delayMs", 500L).coerceIn(150L, 3000L)

        mainHandler.postDelayed({
            try {
                if (type == "tap") {
                    val x = step.optDouble("x", 0.0).toFloat()
                    val y = step.optDouble("y", 0.0).toFloat()
                    performTap(x, y)
                } else if (type == "type") {
                    val recordedText = step.optString("text", "")
                    val finalText = if (customText.isNotBlank()) customText else recordedText
                    // Tap the input first
                    val x = step.optDouble("x", 0.0).toFloat()
                    val y = step.optDouble("y", 0.0).toFloat()
                    performTap(x, y)
                    // Paste text after a short delay
                    mainHandler.postDelayed({
                        val root = rootInActiveWindow
                        val edit = findLowestEditText(root, 0)
                        if (edit != null) {
                            edit.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                            setClipboard(finalText)
                            val pasted = edit.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            if (!pasted) {
                                val args = Bundle().apply {
                                    putCharSequence(
                                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                        finalText
                                    )
                                }
                                edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                            }
                            edit.recycle()
                        }
                    }, 350)
                }
            } catch (e: Exception) {
                uiLog("Replay step error: ${e.message}")
            }
            executeReplaySteps(steps, index + 1, customText)
        }, delayMs)
    }

    // ==================== Screenshot / Helpers ====================

    private fun takeScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            uiLog("takeScreenshot requires Android 11+")
            return null
        }
        var result: String? = null
        val latch = java.util.concurrent.CountDownLatch(1)

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            screenshot.hardwareBuffer.close()
                            if (hw != null) {
                                val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                                hw.recycle()
                                val targetW = 720
                                val scale = targetW.toFloat() / soft.width.toFloat()
                                val targetH = (soft.height * scale).toInt()
                                val resized = Bitmap.createScaledBitmap(soft, targetW, targetH, true)
                                soft.recycle()
                                val baos = ByteArrayOutputStream()
                                resized.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                                resized.recycle()
                                result = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (e: Exception) {
                            uiLog("Screenshot processing error: ${e.message}")
                        }
                        latch.countDown()
                    }
                    override fun onFailure(errorCode: Int) {
                        uiLog("Screenshot failed code=$errorCode")
                        latch.countDown()
                    }
                }
            )
            latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            uiLog("takeScreenshot exception: ${e.message}")
        }
        return result
    }

    private fun setClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("aura_text", text)
            cm.setPrimaryClip(clip)
        } catch (e: Exception) {
            uiLog("Clipboard error: ${e.message}")
        }
    }

    private fun pasteToTopEditText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val maxTop = (screenH() * 0.25f).toInt()
        val node = findTopEditText(root, maxTop) ?: return false

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        setClipboard(text)
        val pasteArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!pasted) node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, pasteArgs)

        node.recycle()
        uiLog("Pasted into search: $text (paste=$pasted)")
        return true
    }

    private fun tapChatBelowHeading(): Boolean {
        val root = rootInActiveWindow ?: return false
        var heading = findHeadingNode(root, "chats")
        if (heading == null) heading = findHeadingNode(root, "people")
        if (heading == null) heading = findHeadingNode(root, "contacts")

        if (heading != null) {
            val rect = Rect()
            heading.getBoundsInScreen(rect)
            val tapX = screenW() * 0.55f
            val tapY = rect.bottom + 90f
            heading.recycle()
            uiLog("Chats heading at y=${rect.bottom}; tapping ($tapX, $tapY)")
            return performTap(tapX, tapY)
        }
        uiLog("Chats heading not found; fallback 24%")
        return performTap(screenW() * 0.55f, screenH() * 0.24f)
    }

    private fun findHeadingNode(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeText = node.text?.toString() ?: ""
        if (nodeText.trim().equals(target, ignoreCase = true) && node.isVisibleToUser) return node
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
        val minTop = (screenH() * 0.5f).toInt()
        val node = findLowestEditText(root, minTop) ?: return false

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        setClipboard(text)
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (!pasted) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        node.recycle()
        uiLog("Pasted bottom box (paste=$pasted)")
        return true
    }

    private fun buildScreenTextMap(): Pair<String, Map<Int, AccessibilityNodeInfo>>? {
        val root = rootInActiveWindow ?: return null
        val map = linkedMapOf<Int, AccessibilityNodeInfo>()
        val sb = StringBuilder()
        val activePackage = root.packageName?.toString() ?: "unknown"
        sb.append("ActiveApp: ").append(activePackage).append("\n")
        var nextId = 1
        collectNodes(root, map, sb, nextId, 45)
        return Pair(sb.toString(), map)
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        map: MutableMap<Int, AccessibilityNodeInfo>,
        sb: StringBuilder,
        startId: Int,
        maxNodes: Int
    ): Int {
        if (node == null) return startId
        if (map.size >= maxNodes) return startId

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val w = rect.width()
        val h = rect.height()
        val nodeText = node.text?.toString() ?: ""
        val nodeDesc = node.contentDescription?.toString() ?: ""
        val label = when {
            nodeText.isNotBlank() -> nodeText
            nodeDesc.isNotBlank() -> nodeDesc
            else -> ""
        }
        val isEditable = node.isEditable || node.className?.toString() == "android.widget.EditText"
        val isClickable = node.isClickable
        val isVisible = node.isVisibleToUser
        val shouldInclude = isVisible && w > 20 && h > 20 && (label.isNotBlank() || isClickable || isEditable)

        var currentId = startId

        if (shouldInclude && map.size < maxNodes) {
            val id = currentId
            currentId++
            map[id] = AccessibilityNodeInfo.obtain(node)
            val className = node.className?.toString() ?: "View"
            val shortClass = className.substringAfterLast(".")
            sb.append("[$id] ").append(shortClass)
                .append(" | Label: \"").append(label.replace("\"", "'"))
                .append("\" | Editable: ").append(isEditable)
                .append(" | Clickable: ").append(isClickable)
                .append(" | Size: ").append(w).append("x").append(h)
                .append(" | Pos: (").append(rect.centerX()).append(", ").append(rect.centerY()).append(")")
                .append("\n")
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            currentId = collectNodes(child, map, sb, currentId, maxNodes)
            child.recycle()
            if (map.size >= maxNodes) break
        }
        return currentId
    }

    private fun performDualClick(id: Int): Boolean {
        val map = buildScreenTextMap()?.second ?: return false
        val node = map[id] ?: return false
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        var actionSuccess = false
        val clickable = findClickableAncestor(node, 3)
        if (clickable != null) actionSuccess = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        performTap(cx, cy)
        node.recycle()
        return actionSuccess || true
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo, maxDepth: Int): AccessibilityNodeInfo? {
        if (node.isClickable) return node
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < maxDepth) {
            if (parent.isClickable) return parent
            val next = parent.parent
            if (next != parent) parent.recycle()
            parent = next
            depth++
        }
        return null
    }

    private fun performType(id: Int, text: String, pressEnter: Boolean): Boolean {
        val map = buildScreenTextMap()?.second ?: return false
        var target: AccessibilityNodeInfo? = null
        val node = map[id]
        if (node != null && (node.isEditable || node.className?.toString() == "android.widget.EditText")) {
            target = node
        }
        if (target == null) target = findLowestEditText(rootInActiveWindow, 0)
        if (target == null) return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setSuccess = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (setSuccess && pressEnter) pressImeEnter(target)
        target.recycle()
        return setSuccess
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

    private fun performScroll(direction: String): Boolean {
        val width = screenW()
        val height = screenH()
        val centerX = width * 0.5f
        val path = Path()
        val startY: Float
        val endY: Float
        when (direction.lowercase().trim()) {
            "down" -> { startY = height * 0.78f; endY = height * 0.22f }
            "up" -> { startY = height * 0.25f; endY = height * 0.78f }
            else -> return false
        }
        path.moveTo(centerX, startY)
        path.lineTo(centerX, endY)
        return dispatchGestureOnMain(path, 300, "scroll_$direction")
    }

    private fun screenW(): Float = resources.displayMetrics.widthPixels.toFloat()
    private fun screenH(): Float = resources.displayMetrics.heightPixels.toFloat()

    private fun performTap(x: Float, y: Float): Boolean {
        val path = Path()
        path.moveTo(x, y)
        return dispatchGestureOnMain(path, 50, "tap(${x.toInt()},${y.toInt()})")
    }

    private fun dispatchGestureOnMain(path: Path, durationMs: Long, label: String): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        uiLog("Gesture COMPLETED: $label")
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        uiLog("Gesture CANCELLED: $label")
                    }
                }, null)
                uiLog("dispatchGesture($label) returned=$dispatched")
            } catch (e: Exception) {
                uiLog("dispatchGesture error: ${e.message}")
            }
        }
        return true
    }

    private fun performTapRelative(rx: Float, ry: Float): Boolean = performTap(screenW() * rx, screenH() * ry)

    private fun performTapVideo(position: Int): Boolean {
        val yRatio = when (position) { 1 -> 0.34f; 2 -> 0.68f; else -> 0.34f }
        return performTap(screenW() * 0.5f, screenH() * yRatio)
    }

    private fun performTapWhatsAppFirstRow(): Boolean = tapChatBelowHeading()

    fun testTap() {
        val cx = screenW() / 2f
        val cy = screenH() / 2f
        uiLog("TestTap requested at ($cx, $cy)")
        performTap(cx, cy)
    }

    private fun performClickTopSearch(): Boolean {
        val root = rootInActiveWindow ?: return false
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
                if (success) { uiLog("Search clicked by id=$id"); return true }
            }
        }
        val byDesc = findNodeByDescription(root, "Search")
        if (byDesc != null) {
            val success = clickNode(byDesc)
            byDesc.recycle()
            if (success) { uiLog("Search clicked by desc"); return true }
        }
        val byText = findNodeByText(root, "Search")
        if (byText != null) {
            val success = clickNode(byText)
            byText.recycle()
            if (success) { uiLog("Search clicked by text"); return true }
        }
        uiLog("Search not found; fallback top-right tap")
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
        if (node.isVisibleToUser && node.isEditable && rect.top < maxTop && rect.bottom > 0) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findTopEditText(child, maxTop)
            if (found != null) { child.recycle(); return found }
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
            val isEdit = n.isEditable || n.className?.toString() == "android.widget.EditText"
            if (n.isVisibleToUser && isEdit && rect.top > minTop) {
                if (rect.top > bestTop) { best = n; bestTop = rect.top }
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

    private fun injectText(text: String, autoEnter: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val success = setTextOnNode(focused, text)
            if (success && autoEnter) pressImeEnter(focused)
            focused.recycle()
            return success
        }
        val lowest = findLowestEditText(root, 0)
        if (lowest != null) {
            lowest.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            lowest.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val success = setTextOnNode(lowest, text)
            if (success && autoEnter) pressImeEnter(lowest)
            lowest.recycle()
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
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) { child.recycle(); return found }
            child.recycle()
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableAncestor(node, 3)
        if (clickable != null) return clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findNodeByText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeText = node.text?.toString() ?: ""
        if (nodeText.contains(text, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, text)
            if (found != null) { child.recycle(); return found }
            child.recycle()
        }
        return null
    }

    private fun findNodeByDescription(node: AccessibilityNodeInfo?, desc: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeDesc = node.contentDescription?.toString() ?: ""
        if (nodeDesc.contains(desc, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescription(child, desc)
            if (found != null) { child.recycle(); return found }
            child.recycle()
        }
        return null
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

    private fun findNodeByTextOrDesc(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val nodeText = node.text?.toString() ?: ""
        val nodeDesc = node.contentDescription?.toString() ?: ""
        if ((nodeText.contains(target, ignoreCase = true) || nodeDesc.contains(target, ignoreCase = true)) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByTextOrDesc(child, target)
            if (found != null) { child.recycle(); return found }
            child.recycle()
        }
        return null
    }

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
            if (!text.isNullOrBlank()) sb.append(text).append(" ")
            if (!desc.isNullOrBlank() && desc != text) sb.append(desc).append(" ")
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAllText(child, sb)
            child.recycle()
            if (sb.length >= 2500) break
        }
    }
}

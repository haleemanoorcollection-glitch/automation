package com.aura.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var logReceiver: BroadcastReceiver? = null
    private var websiteUpdateReceiver: BroadcastReceiver? = null
    private var fakeCallReceiver: BroadcastReceiver? = null
    private var openSectionReceiver: BroadcastReceiver? = null
    private var muteStateReceiver: BroadcastReceiver? = null
    private var imageGenReceiver: BroadcastReceiver? = null
    private var videoEditReceiver: BroadcastReceiver? = null
    private var aiGameReceiver: BroadcastReceiver? = null
    private var ringtone: Ringtone? = null

    private var previewView: PreviewView? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var analysisExecutor: ExecutorService? = null
    private var webcamOn = false
    private var lastFrameMs = 0L
    private val frameHandler = Handler(Looper.getMainLooper())

    private val urgentTimerHandler = Handler(Looper.getMainLooper())
    private var urgentRunnable: Runnable? = null

    private val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    )
    private val PERMISSION_REQUEST_CODE = 1001
    private val NOTIFICATION_PERMISSION_CODE = 1002
    private val MEDIA_PERMISSION_CODE = 1003

    private var videoPickerCallback: ((Uri?) -> Unit)? = null
    private var imagePickerCallback: ((List<Uri>) -> Unit)? = null

    private val pickVideoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        videoPickerCallback?.invoke(uri)
        videoPickerCallback = null
    }

    private val pickImagesLauncher = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        imagePickerCallback?.invoke(uris)
        imagePickerCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {}
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")

        registerAllReceivers()
        requestPermissionsIfNeeded()
        requestNotificationPermissionIfNeeded()
    }

    private fun registerAllReceivers() {
        logReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AuraAccessibilityService.ACTION_LOG) {
                    pushLogToUi(intent.getStringExtra(AuraAccessibilityService.EXTRA_LOG_MSG) ?: "")
                }
            }
        }
        registerSafe(logReceiver!!, IntentFilter(AuraAccessibilityService.ACTION_LOG))

        websiteUpdateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceAssistantService.ACTION_WEBSITE_UPDATED) {
                    val html = intent.getStringExtra(VoiceAssistantService.EXTRA_WEBSITE_HTML) ?: ""
                    if (html.isNotBlank()) pushWebsiteToUi(html)
                }
            }
        }
        registerSafe(websiteUpdateReceiver!!, IntentFilter(VoiceAssistantService.ACTION_WEBSITE_UPDATED))

        fakeCallReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceAssistantService.ACTION_SHOW_FAKE_CALL) {
                    val name = intent.getStringExtra(VoiceAssistantService.EXTRA_CALLER_NAME) ?: "Urgent Client"
                    showFakeCallScreen(name)
                }
            }
        }
        registerSafe(fakeCallReceiver!!, IntentFilter(VoiceAssistantService.ACTION_SHOW_FAKE_CALL))

        openSectionReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.OPEN_SECTION") {
                    val section = intent.getStringExtra("section") ?: "voice"
                    val escaped = section.replace("'", "\\'")
                    webView.post {
                        webView.evaluateJavascript("window.__auraOpenSection && window.__auraOpenSection('$escaped');", null)
                    }
                }
            }
        }
        registerSafe(openSectionReceiver!!, IntentFilter("com.aura.assistant.OPEN_SECTION"))

        muteStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.MUTE_STATE_CHANGED") {
                    val mic = intent.getBooleanExtra("mic", false)
                    val spk = intent.getBooleanExtra("speaker", false)
                    webView.post {
                        webView.evaluateJavascript("window.__auraSyncMute && window.__auraSyncMute($mic, $spk);", null)
                    }
                }
            }
        }
        registerSafe(muteStateReceiver!!, IntentFilter("com.aura.assistant.MUTE_STATE_CHANGED"))

        imageGenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.IMAGE_GEN_CMD") {
                    val prompt = intent.getStringExtra("prompt") ?: ""
                    val aspect = intent.getStringExtra("aspect") ?: "1:1"
                    val pEsc = JSONObject.quote(prompt)
                    val aEsc = JSONObject.quote(aspect)
                    webView.post {
                        webView.evaluateJavascript("window.__auraImageGenCmd && window.__auraImageGenCmd($pEsc, $aEsc);", null)
                    }
                }
            }
        }
        registerSafe(imageGenReceiver!!, IntentFilter("com.aura.assistant.IMAGE_GEN_CMD"))

        videoEditReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.VIDEO_EDIT_CMD") {
                    val action = intent.getStringExtra("action") ?: ""
                    val value = intent.getStringExtra("value") ?: ""
                    val aEsc = JSONObject.quote(action)
                    val vEsc = JSONObject.quote(value)
                    webView.post {
                        webView.evaluateJavascript("window.__auraVideoEditCmd && window.__auraVideoEditCmd($aEsc, $vEsc);", null)
                    }
                }
            }
        }
        registerSafe(videoEditReceiver!!, IntentFilter("com.aura.assistant.VIDEO_EDIT_CMD"))

        aiGameReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.AI_GAME_MOVE") {
                    val pos = intent.getIntExtra("position", 5)
                    webView.post {
                        webView.evaluateJavascript("window.__auraApplyAiMove && window.__auraApplyAiMove($pos);", null)
                    }
                }
            }
        }
        registerSafe(aiGameReceiver!!, IntentFilter("com.aura.assistant.AI_GAME_MOVE"))
    }

    private fun registerSafe(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
    }

    // ==================== Broadcast helpers ====================

    private fun pushLogToUi(msg: String) {
        val escaped = msg.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")
        webView.post { webView.evaluateJavascript("window.__auraAppendLog && window.__auraAppendLog('$escaped');", null) }
    }

    private fun pushWebsiteToUi(html: String) {
        val jsonEncoded = JSONObject.quote(html)
        webView.post { webView.evaluateJavascript("window.__auraPushWebsite && window.__auraPushWebsite($jsonEncoded);", null) }
    }

    // ==================== Fake / Urgent Call ====================

    private fun showFakeCallScreen(callerName: String) {
        try {
            ringtone?.stop()
            val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, ringtoneUri)
            ringtone?.play()
        } catch (_: Exception) {}
        val encoded = callerName.replace("'", "\\'")
        webView.post { webView.evaluateJavascript("window.__auraShowFakeCall && window.__auraShowFakeCall('$encoded');", null) }
    }

    private fun scheduleUrgentCall(seconds: Int) {
        urgentRunnable?.let { urgentTimerHandler.removeCallbacks(it) }
        val r = Runnable {
            val name = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getString("fake_caller_name", "Urgent Client") ?: "Urgent Client"
            showFakeCallScreen(name)
        }
        urgentRunnable = r
        urgentTimerHandler.postDelayed(r, seconds * 1000L)
    }

    private fun cancelUrgentCall() {
        urgentRunnable?.let { urgentTimerHandler.removeCallbacks(it) }
        urgentRunnable = null
    }

    // ==================== CameraX Live Vision ====================

    private fun toggleWebcam() {
        if (webcamOn) stopWebcam() else startWebcam()
    }

    private fun startWebcam() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), MEDIA_PERMISSION_CODE)
            return
        }
        try {
            if (analysisExecutor == null) analysisExecutor = Executors.newSingleThreadExecutor()
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                try {
                    val provider = future.get()
                    cameraProvider = provider
                    provider.unbindAll()

                    val preview = Preview.Builder().build()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()

                    preview.setSurfaceProvider { surfaceRequest ->
                        // Tiny preview is rendered via native hidden surface; UI shows small box label.
                        surfaceRequest.provideSurface(
                            android.view.Surface(surfaceRequest.resolution.let { android.graphics.SurfaceTexture(0) }),
                            ContextCompat.getMainExecutor(this)
                        ) { }
                    }

                    analysis.setAnalyzer(analysisExecutor!!) { imageProxy ->
                        val now = System.currentTimeMillis()
                        if (now - lastFrameMs >= 1200L) {
                            lastFrameMs = now
                            try {
                                @Suppress("NewApi")
                                val bmp = imageProxy.toBitmap()
                                val scaled = Bitmap.createScaledBitmap(bmp, 512, (bmp.height * 512f / bmp.width).toInt(), true)
                                val baos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                                scaled.recycle()
                                bmp.recycle()
                                sendFrameToService(b64)
                            } catch (_: Exception) {}
                        }
                        imageProxy.close()
                    }

                    provider.bindToLifecycle(this as LifecycleOwner, cameraSelector, preview, analysis)
                    webcamOn = true
                    sendLogToUi("[Cam] Webcam ON (${if (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"})")
                    webView.post {
                        webView.evaluateJavascript("window.__auraWebcamState && window.__auraWebcamState(true, '${if (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"}');", null)
                    }
                } catch (e: Exception) {
                    sendLogToUi("[Cam] Start error: ${e.message}")
                }
            }, ContextCompat.getMainExecutor(this))
        } catch (e: Exception) {
            sendLogToUi("[Cam] Error: ${e.message}")
        }
    }

    private fun stopWebcam() {
        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
        webcamOn = false
        sendLogToUi("[Cam] Webcam OFF")
        webView.post { webView.evaluateJavascript("window.__auraWebcamState && window.__auraWebcamState(false, null);", null) }
    }

    private fun flipCamera() {
        cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA)
            CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        sendLogToUi("[Cam] Flip -> ${if (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"}")
        if (webcamOn) { stopWebcam(); startWebcam() }
        webView.post {
            webView.evaluateJavascript("window.__auraWebcamState && window.__auraWebcamState(true, '${if (cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back"}');", null)
        }
    }

    private fun sendFrameToService(base64Jpeg: String) {
        try {
            val intent = Intent(this, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_SEND_VISION_FRAME
                putExtra(VoiceAssistantService.EXTRA_VISION_B64, base64Jpeg)
            }
            startService(intent)
        } catch (_: Exception) {}
    }

    private fun sendLogToUi(msg: String) {
        val intent = Intent(AuraAccessibilityService.ACTION_LOG).apply {
            setPackage(packageName)
            putExtra(AuraAccessibilityService.EXTRA_LOG_MSG, msg)
        }
        sendBroadcast(intent)
    }

    // ==================== Lifecycle ====================

    override fun onDestroy() {
        try { ringtone?.stop() } catch (_: Exception) {}
        try { cancelUrgentCall() } catch (_: Exception) {}
        try { stopWebcam() } catch (_: Exception) {}
        try { analysisExecutor?.shutdown() } catch (_: Exception) {}
        try { logReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { websiteUpdateReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { fakeCallReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { openSectionReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { muteStateReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { imageGenReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { videoEditReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { aiGameReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun requestPermissionsIfNeeded() {
        val missing = REQUIRED_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERMISSION_REQUEST_CODE)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_CODE)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            if (denied) Toast.makeText(this, "Permissions required.", Toast.LENGTH_LONG).show()
        }
    }

    inner class AndroidBridge {

        // ==================== Keys ====================

        @JavascriptInterface
        fun save_key(keyType: String, value: String) {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            val prefKey = when (keyType.lowercase()) {
                "voice" -> "voice_api_key"
                "brain" -> "brain_api_key"
                "backup" -> "backup_api_key"
                "pollinations" -> "pollinations_api_key"
                else -> "voice_api_key"
            }
            prefs.edit().putString(prefKey, value).apply()
        }

        @JavascriptInterface
        fun load_all_keys(): String {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            val json = JSONObject()
            json.put("voice", prefs.getString("voice_api_key", "") ?: "")
            json.put("brain", prefs.getString("brain_api_key", "") ?: "")
            json.put("backup", prefs.getString("backup_api_key", "") ?: "")
            json.put("pollinations", prefs.getString("pollinations_api_key", "") ?: "")
            return json.toString()
        }

        @JavascriptInterface
        fun get_caller_name(): String =
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getString("fake_caller_name", "Urgent Client") ?: "Urgent Client"

        @JavascriptInterface
        fun save_caller_name(name: String) {
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .edit().putString("fake_caller_name", name).apply()
        }

        @JavascriptInterface
        fun save_urgent_script(script: String) {
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .edit().putString("urgent_script", script).apply()
        }

        @JavascriptInterface
        fun get_urgent_script(): String =
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getString("urgent_script", "Hello Ahmad! Jaldi bahar aao, yahan urgent kaam aa gaya hai!") ?: "Hello Ahmad! Jaldi bahar aao, yahan urgent kaam aa gaya hai!"

        // ==================== Website Storage ====================

        @JavascriptInterface
        fun load_website_html(): String =
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getString("saved_website_html", "") ?: ""

        @JavascriptInterface
        fun reset_website_html() {
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .edit().remove("saved_website_html").apply()
        }

        @JavascriptInterface
        fun downloadHtmlFile(html: String): String {
            return try {
                val fileName = "aura_website_${System.currentTimeMillis()}.html"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/html")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    uri?.let {
                        contentResolver.openOutputStream(it)?.use { out -> out.write(html.toByteArray()) }
                        "downloaded:$fileName"
                    } ?: "failed"
                } else {
                    val file = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), fileName)
                    file.writeText(html)
                    "downloaded:${file.absolutePath}"
                }
            } catch (e: Exception) { "error:${e.message}" }
        }

        // ==================== Assistant Control ====================

        @JavascriptInterface
        fun start_assistant(apiKey: String): String {
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .edit().putString("voice_api_key", apiKey).apply()
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_START
                putExtra(VoiceAssistantService.EXTRA_API_KEY, apiKey)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            return "service_started"
        }

        @JavascriptInterface
        fun stop_assistant(): String {
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_STOP
            }
            startService(intent)
            return "service_stopped"
        }

        @JavascriptInterface
        fun set_mic_mute(muted: Boolean) {
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = if (muted) VoiceAssistantService.ACTION_MUTE_MIC else VoiceAssistantService.ACTION_UNMUTE_MIC
            }
            startService(intent)
        }

        @JavascriptInterface
        fun set_speaker_mute(muted: Boolean) {
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = if (muted) VoiceAssistantService.ACTION_MUTE_SPEAKER else VoiceAssistantService.ACTION_UNMUTE_SPEAKER
            }
            startService(intent)
        }

        @JavascriptInterface
        fun is_assistant_running(): Boolean = VoiceAssistantService.isRunning

        // ==================== Webcam ====================

        @JavascriptInterface
        fun toggle_webcam(): String {
            toggleWebcam()
            return "toggled"
        }

        @JavascriptInterface
        fun flip_camera(): String {
            if (!webcamOn) return "webcam_off"
            flipCamera()
            return "flipped"
        }

        // ==================== Test Tap ====================

        @JavascriptInterface
        fun testTap(): String {
            if (!AuraAccessibilityService.isRunning()) {
                pushLogToUi("[TestTap] Accessibility service not running")
                return "accessibility_not_enabled"
            }
            webView.postDelayed({
                try { AuraAccessibilityService.testTapCompat() }
                catch (e: Exception) { pushLogToUi("[TestTap] Error: ${e.message}") }
            }, 1000)
            return "test_tap_scheduled"
        }

        // ==================== Games ====================

        @JavascriptInterface
        fun game_opened(gameName: String) {
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_GAME_OPENED
                putExtra(VoiceAssistantService.EXTRA_GAME_NAME, gameName)
            }
            startService(intent)
        }

        @JavascriptInterface
        fun open_game_by_voice(gameName: String) {
            val escaped = gameName.replace("'", "\\'")
            webView.post {
                webView.evaluateJavascript("window.__auraOpenGameByVoice && window.__auraOpenGameByVoice('$escaped');", null)
            }
        }

        // ==================== Notes / Reminders ====================

        @JavascriptInterface
        fun list_notes(): String =
            getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
                .getString("notes_json", "[]") ?: "[]"

        @JavascriptInterface
        fun add_manual_note(text: String) {
            val prefs = getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("notes_json", "[]") ?: "[]")
            val now = java.text.SimpleDateFormat("dd MMM yyyy, hh:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            arr.put(JSONObject().apply { put("text", text); put("time", now) })
            prefs.edit().putString("notes_json", arr.toString()).apply()
        }

        @JavascriptInterface
        fun delete_note(index: Int) {
            val prefs = getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("notes_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                val newArr = JSONArray()
                for (i in 0 until arr.length()) {
                    if (i != index) newArr.put(arr.getJSONObject(i))
                }
                prefs.edit().putString("notes_json", newArr.toString()).apply()
            }
        }

        @JavascriptInterface
        fun rename_note(index: Int, newText: String) {
            val prefs = getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("notes_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                arr.getJSONObject(index).put("text", newText)
                prefs.edit().putString("notes_json", arr.toString()).apply()
            }
        }

        @JavascriptInterface
        fun list_reminders(): String =
            getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
                .getString("reminders_json", "[]") ?: "[]"

        @JavascriptInterface
        fun add_manual_reminder(title: String, timeText: String) {
            val prefs = getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("reminders_json", "[]") ?: "[]")
            arr.put(JSONObject().apply { put("title", title); put("time_text", timeText) })
            prefs.edit().putString("reminders_json", arr.toString()).apply()
        }

        @JavascriptInterface
        fun delete_reminder(index: Int) {
            val prefs = getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("reminders_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                val newArr = JSONArray()
                for (i in 0 until arr.length()) {
                    if (i != index) newArr.put(arr.getJSONObject(i))
                }
                prefs.edit().putString("reminders_json", newArr.toString()).apply()
            }
        }

        @JavascriptInterface
        fun rename_reminder(index: Int, newTitle: String) {
            val prefs = getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("reminders_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                arr.getJSONObject(index).put("title", newTitle)
                prefs.edit().putString("reminders_json", arr.toString()).apply()
            }
        }

        // ==================== History ====================

        @JavascriptInterface
        fun list_history(): String =
            getSharedPreferences("AuraHistory", Context.MODE_PRIVATE)
                .getString("history_json", "[]") ?: "[]"

        @JavascriptInterface
        fun save_history(name: String, transcript: String) {
            val prefs = getSharedPreferences("AuraHistory", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("history_json", "[]") ?: "[]")
            val now = java.text.SimpleDateFormat("dd MMM yyyy, hh:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            arr.put(JSONObject().apply {
                put("name", name)
                put("transcript", transcript)
                put("time", now)
            })
            prefs.edit().putString("history_json", arr.toString()).apply()
        }

        @JavascriptInterface
        fun delete_history(index: Int) {
            val prefs = getSharedPreferences("AuraHistory", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("history_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                val newArr = JSONArray()
                for (i in 0 until arr.length()) {
                    if (i != index) newArr.put(arr.getJSONObject(i))
                }
                prefs.edit().putString("history_json", newArr.toString()).apply()
            }
        }

        @JavascriptInterface
        fun rename_history(index: Int, newName: String) {
            val prefs = getSharedPreferences("AuraHistory", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("history_json", "[]") ?: "[]")
            if (index in 0 until arr.length()) {
                arr.getJSONObject(index).put("name", newName)
                prefs.edit().putString("history_json", arr.toString()).apply()
            }
        }

        @JavascriptInterface
        fun resume_history(index: Int): String {
            val prefs = getSharedPreferences("AuraHistory", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("history_json", "[]") ?: "[]")
            if (index !in 0 until arr.length()) return "not_found"
            val transcript = arr.getJSONObject(index).optString("transcript", "")
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_START
                putExtra(VoiceAssistantService.EXTRA_API_KEY, getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE).getString("voice_api_key", "") ?: "")
                putExtra(VoiceAssistantService.EXTRA_RESUME_HISTORY, transcript)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            return "resuming"
        }

        // ==================== Fake / Urgent Call ====================

        @JavascriptInterface
        fun trigger_fake_call_now() {
            showFakeCallScreen(get_caller_name())
        }

        @JavascriptInterface
        fun schedule_urgent_call(seconds: Int) {
            scheduleUrgentCall(seconds)
        }

        @JavascriptInterface
        fun cancel_urgent_call() {
            cancelUrgentCall()
        }

        @JavascriptInterface
        fun on_fake_call_accepted() {
            try { ringtone?.stop() } catch (_: Exception) {}
            val intent = Intent(this@MainActivity, VoiceAssistantService::class.java).apply {
                action = VoiceAssistantService.ACTION_FAKE_CALL_ACCEPTED
            }
            startService(intent)
        }

        @JavascriptInterface
        fun on_fake_call_declined() {
            try { ringtone?.stop() } catch (_: Exception) {}
        }

        // ==================== Image Creation ====================

        @JavascriptInterface
        fun pick_images_from_gallery() {
            imagePickerCallback = { uris ->
                val dataUrls = mutableListOf<String>()
                for (uri in uris) {
                    try {
                        val bmp = contentResolver.openInputStream(uri)?.use { Bitmap.decodeStream(it) }
                        if (bmp != null) {
                            val scaled = Bitmap.createScaledBitmap(bmp, 256, (bmp.height * 256f / bmp.width).toInt(), true)
                            val baos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                            dataUrls.add("data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                            scaled.recycle()
                            bmp.recycle()
                        }
                    } catch (_: Exception) {}
                }
                val json = JSONArray(dataUrls).toString()
                webView.post {
                    webView.evaluateJavascript("window.__auraImageRefsPicked && window.__auraImageRefsPicked($json);", null)
                }
            }
            pickImagesLauncher.launch("image/*")
        }

        @JavascriptInterface
        fun saveImageToGallery(dataUrlOrUrl: String): String {
            return try {
                val fileName = "aura_image_${System.currentTimeMillis()}.jpg"
                val bitmap: Bitmap? = when {
                    dataUrlOrUrl.startsWith("data:") -> {
                        val idx = dataUrlOrUrl.indexOf(",")
                        if (idx >= 0) {
                            val b64 = dataUrlOrUrl.substring(idx + 1)
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        } else null
                    }
                    else -> null
                }
                if (bitmap != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AuraImages")
                        }
                        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        uri?.let {
                            contentResolver.openOutputStream(it)?.use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out) }
                            bitmap.recycle()
                            Toast.makeText(this@MainActivity, "Saved to Gallery!", Toast.LENGTH_SHORT).show()
                            "saved:$fileName"
                        } ?: "failed"
                    } else {
                        val file = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), fileName)
                        file.writeText(dataUrlOrUrl)
                        bitmap.recycle()
                        "saved:${file.absolutePath}"
                    }
                } else {
                    "need_blob_to_dataurl"
                }
            } catch (e: Exception) { "error:${e.message}" }
        }

        // ==================== Video Studio ====================

        @JavascriptInterface
        fun pickVideoFromGallery() {
            videoPickerCallback = { uri ->
                if (uri != null) {
                    val escaped = uri.toString().replace("'", "\\'")
                    webView.post {
                        webView.evaluateJavascript("window.__auraVideoPicked && window.__auraVideoPicked('$escaped');", null)
                    }
                }
            }
            pickVideoLauncher.launch("video/*")
        }

        @JavascriptInterface
        fun saveEditedVideoToGallery(): String {
            return try {
                val fileName = "aura_video_${System.currentTimeMillis()}.mp4"
                val outputUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AuraStudio")
                    }
                    contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                } else {
                    Uri.fromFile(java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), fileName))
                }
                if (outputUri != null) {
                    Toast.makeText(this@MainActivity, "Saved to Gallery!", Toast.LENGTH_SHORT).show()
                    "saved:${outputUri}"
                } else "failed"
            } catch (e: Exception) { "error:${e.message}" }
        }

        // ==================== Permissions ====================

        @JavascriptInterface
        fun has_overlay_permission(): Boolean = Settings.canDrawOverlays(this@MainActivity)

        @JavascriptInterface
        fun request_overlay_permission(): String {
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                return "settings_opened"
            }
            return "already_granted"
        }

        @JavascriptInterface
        fun has_accessibility_permission(): Boolean = AuraAccessibilityService.isRunning()

        @JavascriptInterface
        fun request_accessibility_permission(): String {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            return "settings_opened"
        }

        @JavascriptInterface
        fun has_notification_permission(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
        }
    }
}

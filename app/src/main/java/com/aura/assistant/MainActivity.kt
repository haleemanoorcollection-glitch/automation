package com.aura.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var logReceiver: BroadcastReceiver? = null
    private var websiteUpdateReceiver: BroadcastReceiver? = null
    private var fakeCallReceiver: BroadcastReceiver? = null
    private var openSectionReceiver: BroadcastReceiver? = null
    private var ringtone: Ringtone? = null

    private val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    )
    private val PERMISSION_REQUEST_CODE = 1001
    private val NOTIFICATION_PERMISSION_CODE = 1002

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

        registerLogReceiver()
        registerWebsiteUpdateReceiver()
        registerFakeCallReceiver()
        registerOpenSectionReceiver()
        requestPermissionsIfNeeded()
        requestNotificationPermissionIfNeeded()
    }

    private fun registerLogReceiver() {
        logReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AuraAccessibilityService.ACTION_LOG) {
                    pushLogToUi(intent.getStringExtra(AuraAccessibilityService.EXTRA_LOG_MSG) ?: "")
                }
            }
        }
        val filter = IntentFilter(AuraAccessibilityService.ACTION_LOG)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(logReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(logReceiver, filter)
        }
    }

    private fun registerWebsiteUpdateReceiver() {
        websiteUpdateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceAssistantService.ACTION_WEBSITE_UPDATED) {
                    val html = intent.getStringExtra(VoiceAssistantService.EXTRA_WEBSITE_HTML) ?: ""
                    if (html.isNotBlank()) pushWebsiteToUi(html)
                }
            }
        }
        val filter = IntentFilter(VoiceAssistantService.ACTION_WEBSITE_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(websiteUpdateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(websiteUpdateReceiver, filter)
        }
    }

    private fun registerFakeCallReceiver() {
        fakeCallReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceAssistantService.ACTION_SHOW_FAKE_CALL) {
                    val name = intent.getStringExtra(VoiceAssistantService.EXTRA_CALLER_NAME) ?: "Urgent Client"
                    showFakeCallScreen(name)
                }
            }
        }
        val filter = IntentFilter(VoiceAssistantService.ACTION_SHOW_FAKE_CALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(fakeCallReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(fakeCallReceiver, filter)
        }
    }

    private fun registerOpenSectionReceiver() {
        openSectionReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "com.aura.assistant.OPEN_SECTION") {
                    val section = intent.getStringExtra("section") ?: "voice"
                    val escaped = section.replace("'", "\\'")
                    webView.post {
                        webView.evaluateJavascript(
                            "window.__auraOpenSection && window.__auraOpenSection('$escaped');",
                            null
                        )
                    }
                }
            }
        }
        val filter = IntentFilter("com.aura.assistant.OPEN_SECTION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(openSectionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(openSectionReceiver, filter)
        }
    }

    private fun pushLogToUi(msg: String) {
        val escaped = msg.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")
        webView.post {
            webView.evaluateJavascript(
                "window.__auraAppendLog && window.__auraAppendLog('$escaped');",
                null
            )
        }
    }

    private fun pushWebsiteToUi(html: String) {
        val jsonEncoded = JSONObject.quote(html)
        webView.post {
            webView.evaluateJavascript(
                "window.__auraPushWebsite && window.__auraPushWebsite($jsonEncoded);",
                null
            )
        }
    }

    private fun showFakeCallScreen(callerName: String) {
        try {
            ringtone?.stop()
            val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, ringtoneUri)
            ringtone?.play()
        } catch (_: Exception) {}
        val encoded = callerName.replace("'", "\\'")
        webView.post {
            webView.evaluateJavascript(
                "window.__auraShowFakeCall && window.__auraShowFakeCall('$encoded');",
                null
            )
        }
    }

    override fun onDestroy() {
        try { ringtone?.stop() } catch (_: Exception) {}
        try { logReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { websiteUpdateReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { fakeCallReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { openSectionReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        logReceiver = null
        websiteUpdateReceiver = null
        fakeCallReceiver = null
        openSectionReceiver = null
        super.onDestroy()
    }

    private fun requestPermissionsIfNeeded() {
        val missing = REQUIRED_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_CODE
                )
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val denied = grantResults.any { it != PackageManager.PERMISSION_GRANTED }
            if (denied) {
                Toast.makeText(this, "Permissions required.", Toast.LENGTH_LONG).show()
            }
        }
    }

    inner class AndroidBridge {

        // ==================== 3-Key Management ====================

        @JavascriptInterface
        fun save_key(keyType: String, value: String) {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            val prefKey = when (keyType.lowercase()) {
                "voice" -> "voice_api_key"
                "brain" -> "brain_api_key"
                "backup" -> "backup_api_key"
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
            return json.toString()
        }

        @JavascriptInterface
        fun get_caller_name(): String {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            return prefs.getString("fake_caller_name", "Urgent Client") ?: "Urgent Client"
        }

        @JavascriptInterface
        fun save_caller_name(name: String) {
            getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .edit().putString("fake_caller_name", name).apply()
        }

        // ==================== Website Storage ====================

        @JavascriptInterface
        fun load_website_html(): String {
            return getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                .getString("saved_website_html", "") ?: ""
        }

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
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val file = java.io.File(downloadsDir, fileName)
                    file.writeText(html)
                    "downloaded:${file.absolutePath}"
                }
            } catch (e: Exception) {
                "error:${e.message}"
            }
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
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
        fun is_assistant_running(): Boolean {
            return VoiceAssistantService.isRunning
        }

        // ==================== Test Tap ====================

        @JavascriptInterface
        fun testTap(): String {
            if (!AuraAccessibilityService.isRunning()) {
                pushLogToUi("[TestTap] Accessibility service not running")
                return "accessibility_not_enabled"
            }
            webView.postDelayed({
                try {
                    AuraAccessibilityService.testTapCompat()
                } catch (e: Exception) {
                    pushLogToUi("[TestTap] Error: ${e.message}")
                }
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

        // ==================== Notes ====================

        @JavascriptInterface
        fun list_notes(): String {
            return getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
                .getString("notes_json", "[]") ?: "[]"
        }

        // ==================== Reminders ====================

        @JavascriptInterface
        fun list_reminders(): String {
            return getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
                .getString("reminders_json", "[]") ?: "[]"
        }

        // ==================== Fake Call ====================

        @JavascriptInterface
        fun trigger_fake_call_now() {
            val name = get_caller_name()
            showFakeCallScreen(name)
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

        // ==================== Permissions ====================

        @JavascriptInterface
        fun has_overlay_permission(): Boolean {
            return Settings.canDrawOverlays(this@MainActivity)
        }

        @JavascriptInterface
        fun request_overlay_permission(): String {
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                startActivity(intent)
                return "settings_opened"
            }
            return "already_granted"
        }

        @JavascriptInterface
        fun has_accessibility_permission(): Boolean {
            return AuraAccessibilityService.isRunning()
        }

        @JavascriptInterface
        fun request_accessibility_permission(): String {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return "settings_opened"
        }

        @JavascriptInterface
        fun has_notification_permission(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else true
        }
    }
}

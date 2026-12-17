package com.aura.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var logReceiver: BroadcastReceiver? = null
    private var websiteUpdateReceiver: BroadcastReceiver? = null
    private var skillSavedReceiver: BroadcastReceiver? = null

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
        registerSkillSavedReceiver()
        requestPermissionsIfNeeded()
        requestNotificationPermissionIfNeeded()
    }

    private fun registerLogReceiver() {
        logReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AuraAccessibilityService.ACTION_LOG) {
                    val msg = intent.getStringExtra(AuraAccessibilityService.EXTRA_LOG_MSG) ?: ""
                    pushLogToUi(msg)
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
                    if (html.isNotBlank()) {
                        pushWebsiteToUi(html)
                    }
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

    private fun registerSkillSavedReceiver() {
        skillSavedReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AuraAccessibilityService.ACTION_SKILL_SAVED) {
                    pushLogToUi("[Skills] Saved — refreshing list")
                    webView.post {
                        webView.evaluateJavascript(
                            "window.__auraRefreshSkills && window.__auraRefreshSkills();",
                            null
                        )
                    }
                }
            }
        }
        val filter = IntentFilter(AuraAccessibilityService.ACTION_SKILL_SAVED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(skillSavedReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(skillSavedReceiver, filter)
        }
    }

    private fun pushLogToUi(msg: String) {
        val escaped = msg
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", " ")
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

    override fun onDestroy() {
        try { logReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { websiteUpdateReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { skillSavedReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        logReceiver = null
        websiteUpdateReceiver = null
        skillSavedReceiver = null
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
                Toast.makeText(this, "Microphone and camera permissions are required.", Toast.LENGTH_LONG).show()
            }
        }
    }

    inner class AndroidBridge {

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
        fun get_key(keyType: String): String {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            val prefKey = when (keyType.lowercase()) {
                "voice" -> "voice_api_key"
                "brain" -> "brain_api_key"
                "backup" -> "backup_api_key"
                else -> "voice_api_key"
            }
            return prefs.getString(prefKey, "") ?: ""
        }

        @JavascriptInterface
        fun load_website_html(): String {
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            return prefs.getString("saved_website_html", "") ?: ""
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
                        contentResolver.openOutputStream(it)?.use { out ->
                            out.write(html.toByteArray())
                        }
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
        fun is_assistant_running(): Boolean {
            return VoiceAssistantService.isRunning
        }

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

        // ==================== Teach Skills Bridge ====================

        @JavascriptInterface
        fun list_skills(): String {
            val prefs = getSharedPreferences("AuraSkills", Context.MODE_PRIVATE)
            val raw = prefs.getString("skills_json", "[]") ?: "[]"
            return raw
        }

        @JavascriptInterface
        fun rename_skill(skillId: String, newName: String) {
            if (skillId.isBlank() || newName.isBlank()) return
            val prefs = getSharedPreferences("AuraSkills", Context.MODE_PRIVATE)
            val raw = prefs.getString("skills_json", "[]") ?: "[]"
            try {
                val arr = JSONArray(raw)
                val updated = JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("id") == skillId) {
                        obj.put("name", newName)
                    }
                    updated.put(obj)
                }
                prefs.edit().putString("skills_json", updated.toString()).apply()
            } catch (e: Exception) {
                pushLogToUi("[Skills] rename error: ${e.message}")
            }
        }

        @JavascriptInterface
        fun delete_skill(skillId: String) {
            if (skillId.isBlank()) return
            val prefs = getSharedPreferences("AuraSkills", Context.MODE_PRIVATE)
            val raw = prefs.getString("skills_json", "[]") ?: "[]"
            try {
                val arr = JSONArray(raw)
                val updated = JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("id") != skillId) {
                        updated.put(obj)
                    }
                }
                prefs.edit().putString("skills_json", updated.toString()).apply()
            } catch (e: Exception) {
                pushLogToUi("[Skills] delete error: ${e.message}")
            }
        }

        @JavascriptInterface
        fun start_teach_skill(skillName: String): String {
            if (skillName.isBlank()) return "empty_name"
            if (!AuraAccessibilityService.isRunning()) {
                pushLogToUi("[Skills] Accessibility service not running")
                return "accessibility_not_enabled"
            }
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                pushLogToUi("[Skills] Overlay permission required")
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                startActivity(intent)
                return "overlay_permission_required"
            }
            try {
                // Pause Gemini mic if running and start floating recorder
                val skillId = "skill_" + System.currentTimeMillis()
                AuraAccessibilityService.startSkillRecording(skillId, skillName)
                // Send user to Home Screen so they can navigate to target app
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(homeIntent)
                return "recorder_started"
            } catch (e: Exception) {
                pushLogToUi("[Skills] start error: ${e.message}")
                return "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun play_skill(skillId: String, customText: String): String {
            if (skillId.isBlank()) return "empty_id"
            if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
            return AuraAccessibilityService.replaySkillById(skillId, customText)
        }

        // ==================== Permission Helpers ====================

        @JavascriptInterface
        fun has_overlay_permission(): Boolean = Settings.canDrawOverlays(this@MainActivity)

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
        fun has_accessibility_permission(): Boolean = AuraAccessibilityService.isRunning()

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            }
            return true
        }
    }
}

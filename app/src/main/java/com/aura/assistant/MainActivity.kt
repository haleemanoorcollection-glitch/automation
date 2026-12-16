package com.aura.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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

    override fun onDestroy() {
        try {
            logReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        logReceiver = null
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
                Toast.makeText(
                    this,
                    "Microphone and camera permissions are required.",
                    Toast.LENGTH_LONG
                ).show()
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
            // Delay 1 second so user can switch to target app if desired
            webView.postDelayed({
                try {
                    // Trigger via service instance
                    val serviceIntent = Intent(AuraAccessibilityService.ACTION_LOG).apply {
                        setPackage(packageName)
                        putExtra(AuraAccessibilityService.EXTRA_LOG_MSG, "[TestTap] Triggering center tap")
                    }
                    sendBroadcast(serviceIntent)
                    AuraAccessibilityService.testTapCompat()
                } catch (e: Exception) {
                    pushLogToUi("[TestTap] Error: ${e.message}")
                }
            }, 1000)
            return "test_tap_scheduled"
        }

        // ==================== Permission Helpers ====================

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
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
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

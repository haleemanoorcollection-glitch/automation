package com.aura.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.AlarmClock
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var stopReceiver: BroadcastReceiver? = null

    private val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    )
    private val PERMISSION_REQUEST_CODE = 1001
    private val NOTIFICATION_PERMISSION_CODE = 1002

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
        }

        WebView.setWebContentsDebuggingEnabled(true)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val resources = request.resources
                val granted = mutableListOf<String>()
                for (resource in resources) {
                    if (resource == PermissionRequest.RESOURCE_AUDIO_CAPTURE) {
                        granted.add(resource)
                    }
                }
                if (granted.isNotEmpty()) {
                    request.grant(granted.toTypedArray())
                } else {
                    request.deny()
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")

        setupStopReceiver()
        requestPermissionsIfNeeded()
        requestNotificationPermissionIfNeeded()
    }

    private fun setupStopReceiver() {
        stopReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceAssistantService.ACTION_STOP) {
                    // Call JS stop function
                    webView.post {
                        webView.evaluateJavascript(
                            "window.__auraStopFromNative && window.__auraStopFromNative();",
                            null
                        )
                    }
                    stopAssistantForeground()
                }
            }
        }
        val filter = IntentFilter(VoiceAssistantService.ACTION_STOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stopReceiver, filter)
        }
    }

    override fun onDestroy() {
        try {
            stopReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        stopReceiver = null
        releaseScreenWakeLock()
        stopService(Intent(this, VoiceAssistantService::class.java))
        super.onDestroy()
    }

    // Prevent WebView from pausing when user opens YouTube/WhatsApp
    override fun onPause() {
        // Intentionally do NOT call super.onPause() to keep WebView timers/JS alive
        // WebView is kept active; audio continues in foreground service.
    }

    override fun onStop() {
        // Same: keep WebView running while app is in background
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
    }

    private fun startAssistantForeground() {
        val intent = Intent(this, VoiceAssistantService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        acquireScreenWakeLock()
    }

    private fun stopAssistantForeground() {
        stopService(Intent(this, VoiceAssistantService::class.java))
        releaseScreenWakeLock()
    }

    private fun acquireScreenWakeLock() {
        try {
            if (screenWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                screenWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "AuraAssistant::ActivityWakeLock"
                )
                screenWakeLock?.setReferenceCounted(false)
            }
            screenWakeLock?.acquire(60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseScreenWakeLock() {
        try {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        } catch (_: Exception) {}
    }

    private fun requestPermissionsIfNeeded() {
        val missing = REQUIRED_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                missing.toTypedArray(),
                PERMISSION_REQUEST_CODE
            )
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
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
                    "Microphone and camera permissions are required for the assistant.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun open_app(app_name: String): String {
            val packageCandidates: List<String> = when (app_name.lowercase().trim()) {
                "youtube" -> listOf("com.google.android.youtube")
                "whatsapp" -> listOf("com.whatsapp", "com.whatsapp.w4b")
                "chrome" -> listOf("com.android.chrome")
                "camera" -> listOf("com.android.camera2", "com.sec.android.app.camera", "com.google.android.GoogleCamera")
                "clock" -> listOf("com.google.android.deskclock", "com.sec.android.app.clockpackage", "com.android.deskclock")
                "calendar" -> listOf("com.google.android.calendar", "com.samsung.android.calendar")
                "calculator" -> listOf("com.google.android.calculator", "com.sec.android.app.popupcalculator")
                "maps" -> listOf("com.google.android.apps.maps")
                "gallery" -> listOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery")
                "settings" -> listOf("com.android.settings")
                else -> return "unknown_app"
            }

            return try {
                var launched = false
                for (pkg in packageCandidates) {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                        launched = true
                        break
                    }
                }
                if (launched) {
                    "opened"
                } else {
                    // Fallback: Play Store
                    val primary = packageCandidates.first()
                    val marketIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=$primary")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(marketIntent)
                        "store_opened"
                    } catch (e: Exception) {
                        "app_not_found"
                    }
                }
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun search_youtube(query: String): String {
            return try {
                val trimmed = query.trim()
                if (trimmed.isEmpty()) return "empty_query"

                // Try YouTube app first
                val ytIntent = Intent(Intent.ACTION_SEARCH).apply {
                    setPackage("com.google.android.youtube")
                    putExtra("query", trimmed)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(ytIntent)
                    return "youtube_search_opened"
                } catch (_: Exception) {}

                // Fallback 1: YouTube app deep link
                val ytSearchUri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(trimmed))
                val ytView = Intent(Intent.ACTION_VIEW, ytSearchUri).apply {
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(ytView)
                    return "youtube_search_opened"
                } catch (_: Exception) {}

                // Fallback 2: browser
                val browserIntent = Intent(Intent.ACTION_VIEW, ytSearchUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
                "browser_search_opened"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun set_alarm(hour: Int, minute: Int, message: String): String {
            return try {
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    putExtra(AlarmClock.EXTRA_MESSAGE, message)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                "alarm_set"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun set_timer(seconds: Int, message: String): String {
            return try {
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    putExtra(AlarmClock.EXTRA_MESSAGE, message)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                "timer_set"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun get_battery_level(): String {
            return try {
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (level in 0..100) level.toString() else "unknown"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun toggle_flashlight(state: Boolean): String {
            return try {
                val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                    val characteristics = cameraManager.getCameraCharacteristics(id)
                    characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return "no_flash"

                cameraManager.setTorchMode(cameraId, state)
                if (state) "flash_on" else "flash_off"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun adjust_volume(direction: String): String {
            return try {
                val adjust = when (direction.lowercase().trim()) {
                    "up" -> AudioManager.ADJUST_RAISE
                    "down" -> AudioManager.ADJUST_LOWER
                    else -> return "invalid_direction"
                }
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    adjust,
                    AudioManager.FLAG_SHOW_UI
                )
                if (direction == "up") "volume_up" else "volume_down"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }

        @JavascriptInterface
        fun start_foreground_service(): String {
            startAssistantForeground()
            return "service_started"
        }

        @JavascriptInterface
        fun stop_foreground_service(): String {
            stopAssistantForeground()
            return "service_stopped"
        }
    }
}

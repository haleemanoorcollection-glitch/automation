package com.aura.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.UserManager
import android.provider.AlarmClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

class VoiceAssistantService : Service() {

    companion object {
        const val CHANNEL_ID = "aura_assistant_channel"
        const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.aura.assistant.ACTION_START_ASSISTANT"
        const val ACTION_STOP = "com.aura.assistant.ACTION_STOP_ASSISTANT"
        const val EXTRA_API_KEY = "api_key"

        const val WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val MODEL = "models/gemini-4-live"
        const val VOICE_NAME = "Leda"

        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
        const val CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_MONO
        const val CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        const val SYSTEM_INSTRUCTION = "You are a friendly, intelligent female AI personal assistant from Pakistan. Speak naturally in conversational Pakistani Urdu (everyday spoken Urdu mixed naturally with common English tech words like YouTube, Wi-Fi, camera, volume, app). Keep your tone polite, warm, natural, and concise—never robotic or overly formal Hindi. Immediately execute device tools when asked and confirm briefly in natural Pakistani Urdu. CRITICAL: When you receive [START_GREETING], speak first and say: 'Assalamualaikum, main sun rahi hoon. Bataiye aaj kya kaam hai?' Do NOT say Waalaikum Assalam."

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var isSetupComplete = false
    private var micJob: Job? = null

    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfAndCleanup()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: ""
                if (apiKey.isBlank()) {
                    stopSelfAndCleanup()
                    return START_NOT_STICKY
                }
                startForeground(NOTIFICATION_ID, buildNotification())
                startSession(apiKey)
            }
            else -> {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        }
        return START_STICKY
    }

    private fun startSession(apiKey: String) {
        serviceScope.launch {
            initAudio()
            connectWebSocket(apiKey)
        }
    }

    // ==================== Audio Init ====================
    private fun initAudio() {
        try {
            val minBufIn = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT
            )
            val bufSizeIn = maxOf(minBufIn, 2048)

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                CHANNEL_CONFIG_IN,
                AUDIO_FORMAT,
                bufSizeIn
            )

            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioRecord!!.audioSessionId)
                echoCanceler?.enabled = true
            }

            val minBufOut = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE, CHANNEL_CONFIG_OUT, AUDIO_FORMAT
            )
            val bufSizeOut = maxOf(minBufOut, 4096)

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AUDIO_FORMAT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG_OUT)
                        .build()
                )
                .setBufferSizeInBytes(bufSizeOut)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            audioTrack?.play()
            audioRecord?.startRecording()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ==================== WebSocket ====================
    private fun connectWebSocket(apiKey: String) {
        val client = OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url("$WS_URL?key=$apiKey")
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSetupMessage(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                t.printStackTrace()
                stopSelfAndCleanup()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                stopSelfAndCleanup()
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", MODEL)
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", VOICE_NAME)
                            })
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", SYSTEM_INSTRUCTION)
                    }))
                })
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", buildFunctionDeclarations())
                }))
            })
        }
        ws.send(setup.toString())
    }

    private fun buildFunctionDeclarations(): JSONArray {
        val declarations = JSONArray()

        declarations.put(JSONObject().apply {
            put("name", "open_app")
            put("description", "Opens an app on the device. Supported apps: youtube, whatsapp, whatsapp_business, whatsapp_copy, chrome, camera, clock, calendar, calculator, maps, gallery, settings.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("app_name", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The name of the app to open")
                    })
                })
                put("required", JSONArray().put("app_name"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "search_youtube")
            put("description", "Search YouTube for a query string.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("query", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The search query to find on YouTube")
                    })
                })
                put("required", JSONArray().put("query"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "set_alarm")
            put("description", "Sets an alarm at a specific hour and minute.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("hour", JSONObject().apply {
                        put("type", "INTEGER")
                        put("description", "Hour in 24-hour format (0-23)")
                    })
                    put("minute", JSONObject().apply {
                        put("type", "INTEGER")
                        put("description", "Minute (0-59)")
                    })
                    put("message", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Optional label for the alarm")
                    })
                })
                put("required", JSONArray().put("hour").put("minute"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "set_timer")
            put("description", "Sets a countdown timer for a number of seconds.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("seconds", JSONObject().apply {
                        put("type", "INTEGER")
                        put("description", "Duration in seconds")
                    })
                    put("message", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Optional label for the timer")
                    })
                })
                put("required", JSONArray().put("seconds"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "toggle_flashlight")
            put("description", "Turns the camera flashlight on or off.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("state", JSONObject().apply {
                        put("type", "BOOLEAN")
                        put("description", "true to turn on, false to turn off")
                    })
                })
                put("required", JSONArray().put("state"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "adjust_volume")
            put("description", "Adjusts the media volume up or down.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("direction", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Direction to adjust volume: up or down")
                    })
                })
                put("required", JSONArray().put("direction"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "get_battery_level")
            put("description", "Returns the current device battery percentage.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject())
            })
        })

        // NEW: close_or_navigate
        declarations.put(JSONObject().apply {
            put("name", "close_or_navigate")
            put("description", "Navigate the device UI. action: home (go to home screen / close current app), back (go back one screen).")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("action", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "home or back")
                    })
                })
                put("required", JSONArray().put("action"))
            })
        })

        // NEW: type_text_on_screen
        declarations.put(JSONObject().apply {
            put("name", "type_text_on_screen")
            put("description", "Types text into the currently focused or visible editable input field on screen (e.g. an open WhatsApp chat input box). Does NOT press Send.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("text", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The text to type into the input field")
                    })
                })
                put("required", JSONArray().put("text"))
            })
        })

        // NEW: send_whatsapp_message
        declarations.put(JSONObject().apply {
            put("name", "send_whatsapp_message")
            put("description", "Opens WhatsApp, searches for a chat by name, opens it, and types a message into the input box (leaves Send button for user to tap).")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("app_type", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "whatsapp, whatsapp_business, or whatsapp_copy")
                    })
                    put("chat_name", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Name of the friend or group to search for")
                    })
                    put("message_text", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The message text to type into the chat")
                    })
                })
                put("required", JSONArray().put("app_type").put("chat_name").put("message_text"))
            })
        })

        return declarations
    }

    private fun handleServerMessage(rawText: String) {
        try {
            val message = JSONObject(rawText)

            if (message.has("setupComplete")) {
                isSetupComplete = true
                startMicStreaming()
                sendGreetingTrigger()
                return
            }

            if (message.has("serverContent")) {
                val serverContent = message.getJSONObject("serverContent")
                if (serverContent.has("modelTurn")) {
                    val modelTurn = serverContent.getJSONObject("modelTurn")
                    if (modelTurn.has("parts")) {
                        val parts = modelTurn.getJSONArray("parts")
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            if (part.has("inlineData")) {
                                val inlineData = part.getJSONObject("inlineData")
                                val mimeType = inlineData.optString("mimeType", "")
                                if (mimeType.startsWith("audio/")) {
                                    val base64Audio = inlineData.getString("data")
                                    playAudioChunk(base64Audio)
                                }
                            }
                        }
                    }
                }
                return
            }

            if (message.has("toolCall")) {
                handleToolCall(message.getJSONObject("toolCall"))
                return
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun sendGreetingTrigger() {
        val ws = webSocket ?: return
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "[START_GREETING]")
                    }))
                }))
                put("turnComplete", true)
            })
        }
        ws.send(msg.toString())
    }

    // ==================== Mic Streaming ====================
    private fun startMicStreaming() {
        micJob?.cancel()
        micJob = serviceScope.launch {
            val record = audioRecord ?: return@launch
            val buffer = ShortArray(2048)
            while (isSetupComplete && isRunning) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val bytes = ShortArray(read).also { System.arraycopy(buffer, 0, it, 0, read) }
                    val byteArray = ByteArray(bytes.size * 2)
                    for (i in bytes.indices) {
                        val v = bytes[i].toInt()
                        byteArray[i * 2] = (v and 0xFF).toByte()
                        byteArray[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    val base64 = Base64.getEncoder().encodeToString(byteArray)
                    val msg = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("audio", JSONObject().apply {
                                put("data", base64)
                                put("mimeType", "audio/pcm;rate=16000")
                            })
                        })
                    }
                    webSocket?.send(msg.toString())
                }
            }
        }
    }

    // ==================== Audio Playback ====================
    private fun playAudioChunk(base64Data: String) {
        val track = audioTrack ?: return
        val bytes = Base64.getDecoder().decode(base64Data)
        val shorts = ShortArray(bytes.size / 2)
        for (i in shorts.indices) {
            val low = bytes[i * 2].toInt() and 0xFF
            val high = bytes[i * 2 + 1].toInt()
            shorts[i] = ((high shl 8) or low).toShort()
        }
        track.write(shorts, 0, shorts.size)
    }

    // ==================== Tool Handling ====================
    private fun handleToolCall(toolCall: JSONObject) {
        val functionCalls = toolCall.optJSONArray("functionCalls") ?: return
        val responses = JSONArray()

        for (i in 0 until functionCalls.length()) {
            val call = functionCalls.getJSONObject(i)
            val name = call.getString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            val result = executeTool(name, args)

            responses.put(JSONObject().apply {
                put("id", call.optString("id", ""))
                put("name", name)
                put("response", JSONObject().apply {
                    put("result", result)
                })
            })
        }

        val msg = JSONObject().apply {
            put("toolResponse", JSONObject().apply {
                put("functionResponses", responses)
            })
        }
        webSocket?.send(msg.toString())
    }

    private fun executeTool(name: String, args: JSONObject): String {
        return when (name) {
            "open_app" -> openApp(args.optString("app_name", ""))
            "search_youtube" -> searchYouTube(args.optString("query", ""))
            "set_alarm" -> setAlarm(
                args.optInt("hour", -1),
                args.optInt("minute", -1),
                args.optString("message", "Alarm")
            )
            "set_timer" -> setTimer(
                args.optInt("seconds", -1),
                args.optString("message", "Aura Timer")
            )
            "toggle_flashlight" -> toggleFlashlight(args.optBoolean("state", false))
            "adjust_volume" -> adjustVolume(args.optString("direction", ""))
            "get_battery_level" -> getBatteryLevel()
            "close_or_navigate" -> closeOrNavigate(args.optString("action", ""))
            "type_text_on_screen" -> typeTextOnScreen(args.optString("text", ""))
            "send_whatsapp_message" -> sendWhatsAppMessage(
                args.optString("app_type", "whatsapp"),
                args.optString("chat_name", ""),
                args.optString("message_text", "")
            )
            else -> "unknown_tool"
        }
    }

    private fun openApp(appName: String): String {
        val candidates: List<String> = when (appName.lowercase().trim()) {
            "youtube" -> listOf("com.google.android.youtube")
            "whatsapp" -> listOf("com.whatsapp")
            "whatsapp_business" -> listOf("com.whatsapp.w4b")
            "whatsapp_copy" -> return openWhatsAppCopy()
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
            for (pkg in candidates) {
                val intent = packageManager.getLaunchIntentForPackage(pkg)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    return "opened"
                }
            }
            "app_not_found"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun openWhatsAppCopy(): String {
        return try {
            val userManager = getSystemService(Context.USER_SERVICE) as UserManager
            val launcherApps = getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            val mainUser = android.os.Process.myUserHandle()

            for (profile in userManager.userProfiles) {
                if (profile == mainUser) continue
                val activities = launcherApps.getActivityList("com.whatsapp", profile)
                if (activities.isNotEmpty()) {
                    val component = android.content.ComponentName(
                        activities[0].applicationInfo.packageName,
                        activities[0].name
                    )
                    launcherApps.startMainActivity(component, profile, null, null)
                    return "whatsapp_copy_opened"
                }
            }
            "whatsapp_copy_not_found"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun searchYouTube(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return "empty_query"
        return try {
            val ytIntent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra("query", trimmed)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(ytIntent)
                return "youtube_search_opened"
            } catch (_: Exception) {}

            val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(trimmed))
            val ytView = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(ytView)
                return "youtube_search_opened"
            } catch (_: Exception) {}

            val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(browserIntent)
            "browser_search_opened"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    // FIXED: No resolveActivity() check — Samsung One UI often returns null for this
    private fun setAlarm(hour: Int, minute: Int, message: String): String {
        if (hour !in 0..23 || minute !in 0..59) return "invalid_time"
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, message.ifBlank { "Alarm" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "alarm_set"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun setTimer(seconds: Int, message: String): String {
        if (seconds <= 0) return "invalid_duration"
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "timer_set"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun toggleFlashlight(state: Boolean): String {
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

    private fun adjustVolume(direction: String): String {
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

    private fun getBatteryLevel(): String {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level in 0..100) level.toString() else "unknown"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    // ==================== NEW: Accessibility Tools ====================

    private fun closeOrNavigate(action: String): String {
        if (!AuraAccessibilityService.isRunning()) {
            return "accessibility_not_enabled"
        }
        return when (action.lowercase().trim()) {
            "home", "close_app" -> {
                val success = AuraAccessibilityService.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                )
                if (success) "home_pressed" else "home_failed"
            }
            "back" -> {
                val success = AuraAccessibilityService.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                )
                if (success) "back_pressed" else "back_failed"
            }
            else -> "invalid_action"
        }
    }

    private fun typeTextOnScreen(text: String): String {
        if (!AuraAccessibilityService.isRunning()) {
            return "accessibility_not_enabled"
        }
        if (text.isBlank()) return "empty_text"
        val success = AuraAccessibilityService.typeText(text)
        return if (success) "text_typed" else "text_type_failed"
    }

    private fun sendWhatsAppMessage(appType: String, chatName: String, messageText: String): String {
        if (!AuraAccessibilityService.isRunning()) {
            return "accessibility_not_enabled"
        }
        if (chatName.isBlank() || messageText.isBlank()) {
            return "empty_chat_or_message"
        }

        serviceScope.launch {
            try {
                // Step 1: Launch WhatsApp
                when (appType.lowercase().trim()) {
                    "whatsapp" -> openApp("whatsapp")
                    "whatsapp_business" -> openApp("whatsapp_business")
                    "whatsapp_copy" -> openWhatsAppCopy()
                    else -> openApp("whatsapp")
                }

                delay(1500)

                // Step 2: Find and click Search icon/button
                val searchClicked = AuraAccessibilityService.findAndClickNodeByDescription("Search")
                    || AuraAccessibilityService.findAndClickNodeByText("Search")
                    || AuraAccessibilityService.findAndClickNodeByViewId("com.whatsapp:id/menuitem_search")
                    || AuraAccessibilityService.findAndClickNodeByViewId("com.whatsapp:id/search")

                if (!searchClicked) {
                    // Try the search bar directly (newer WhatsApp versions)
                    AuraAccessibilityService.findAndClickNodeByText("Search")
                }

                delay(1200)

                // Step 3: Type chat name into search field
                val typedSearch = AuraAccessibilityService.typeText(chatName)
                if (!typedSearch) {
                    return@launch
                }

                delay(1200)

                // Step 4: Click first matching chat item
                val chatClicked = AuraAccessibilityService.findAndClickNodeByText(chatName)
                    || AuraAccessibilityService.findAndClickNodeByDescription(chatName)

                if (!chatClicked) {
                    return@launch
                }

                delay(800)

                // Step 5: Find message input box and type message
                val typedMessage = AuraAccessibilityService.setTextOnNodeByViewId(
                    "com.whatsapp:id/entry", messageText
                ) || AuraAccessibilityService.typeText(messageText)

                // Leave Send button for user to tap — do NOT auto-send
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        return "whatsapp_automation_started"
    }

    // ==================== Notification & Lifecycle ====================
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aura Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Aura JARVIS live voice session"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VoiceAssistantService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Aura Assistant")
            .setContentText("Aura JARVIS is active — tap Stop to end")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AuraAssistant::VoiceWakeLock"
        )
        wakeLock?.acquire(60 * 60 * 1000L)
    }

    private fun stopSelfAndCleanup() {
        isRunning = false
        isSetupComplete = false
        micJob?.cancel()
        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        serviceScope.cancel()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        try { webSocket?.close(1000, "Destroyed") } catch (_: Exception) {}
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

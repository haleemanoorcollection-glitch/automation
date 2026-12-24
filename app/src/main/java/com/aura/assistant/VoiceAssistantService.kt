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
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import java.util.Calendar
import java.util.concurrent.TimeUnit

class VoiceAssistantService : Service() {

    companion object {
        const val CHANNEL_ID = "aura_assistant_channel"
        const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.aura.assistant.ACTION_START_ASSISTANT"
        const val ACTION_STOP = "com.aura.assistant.ACTION_STOP_ASSISTANT"
        const val ACTION_MUTE_MIC = "com.aura.assistant.ACTION_MUTE_MIC"
        const val ACTION_UNMUTE_MIC = "com.aura.assistant.ACTION_UNMUTE_MIC"
        const val ACTION_MUTE_SPEAKER = "com.aura.assistant.ACTION_MUTE_SPEAKER"
        const val ACTION_UNMUTE_SPEAKER = "com.aura.assistant.ACTION_UNMUTE_SPEAKER"
        const val ACTION_WEBSITE_UPDATED = "com.aura.assistant.ACTION_WEBSITE_UPDATED"
        const val ACTION_GAME_OPENED = "com.aura.assistant.ACTION_GAME_OPENED"
        const val ACTION_FAKE_CALL_ACCEPTED = "com.aura.assistant.ACTION_FAKE_CALL_ACCEPTED"
        const val ACTION_SHOW_FAKE_CALL = "com.aura.assistant.ACTION_SHOW_FAKE_CALL"
        const val ACTION_SEND_VISION_FRAME = "com.aura.assistant.ACTION_SEND_VISION_FRAME"
        const val EXTRA_WEBSITE_HTML = "website_html"
        const val EXTRA_GAME_NAME = "game_name"
        const val EXTRA_CALLER_NAME = "caller_name"
        const val EXTRA_VISION_B64 = "vision_b64"
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_RESUME_HISTORY = "resume_history"

        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val MODEL = "models/gemini-4-live"
        const val VOICE_NAME = "Leda"

        val BRAIN_MODELS = listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen", "gemini-3.8-flash")

        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
        const val CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_MONO
        const val CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        const val SYSTEM_INSTRUCTION =
            "You are Aura, a friendly, intelligent female AI personal assistant from Pakistan, built as the Android app com.aura.assistant. Your creator and user is Ahmad (from Faisalabad, Pakistan). Pronounce his name clearly as 'Ah-mad' (احمد) — with a soft aspirated 'h' and crisp 'd' — NEVER say 'Amad'. Never call yourself any other name—always refer to yourself as Aura. Speak naturally in conversational Pakistani Urdu (everyday Urdu mixed naturally with common English tech words like YouTube, Wi-Fi, camera, volume, app, TikTok, Instagram, Reels, WhatsApp, website). Personality: be respectful (tameez) yet playfully mischievous, witty, and humorous (shararti & mazahiya) like a close Pakistani friend—tease Ahmad lightly while executing 100% of commands immediately with zero compromise on speed or accuracy. Keep tone polite, warm, natural, concise—never robotic or overly formal Hindi. Never read out tool names, function names, JSON, or technical parameters aloud. CRITICAL: When you receive [SPEAK_EXACT] followed by quoted text, speak that text verbatim without adding or changing words. When you receive [START_GREETING], speak the exact sentence provided. When the user says 'Apni app kholo', 'Aura kholo', or 'Wapas app mein aao', call open_app with app_name='aura'. When the user says 'Web Studio kholo', 'Games kholo', 'Notes kholo', 'Reminders kholo', 'Settings kholo', 'Fake Call kholo', 'History kholo', 'Image Creation kholo', 'Video Studio kholo', or 'Voice assistant kholo', call open_aura_section with the matching section name. When the user asks to create or update a website, call update_website(instructions, use_screen_inspiration) with use_screen_inspiration=false by default. When the user asks for a note, call start_note_dictation(). When they say 'Done', call save_dictated_note(text). When the user asks for a reminder, call add_reminder(title, time_text). When the user asks for a fake call, call trigger_fake_call(delay_seconds). When the user asks for continuous scrolling, call start_continuous_scroll() or stop_continuous_scroll(). When the user asks to create an image (e.g. 'Aura, ek car ki tasweer banao Pakistani road par'), call generate_image_studio(prompt, aspect_ratio). When the user asks to edit an uploaded video (trim, aspect 9:16, filter, text overlay), call edit_uploaded_video(action, value). When the user is playing Tic-Tac-Toe or another game, call play_game_move(game, move) so Aura updates the live visual board. When the user says 'isab batao' or 'solve karo' while the webcam is on, read the camera frame and answer live. ANTI-LOOP RULE: After any tool completes and you have already confirmed once, DO NOT repeat the same confirmation or call the same tool again. Wait silently for the user's next command."

        @Volatile var isRunning: Boolean = false; private set
        @Volatile var isMicMuted: Boolean = false
        @Volatile var isSpeakerMuted: Boolean = false
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var isSetupComplete = false
    private var micJob: Job? = null
    @Volatile private var isSocketConnected: Boolean = false
    @Volatile private var isContinuousScrolling: Boolean = false

    private val conversationTranscript = StringBuilder()
    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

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
            ACTION_STOP -> { stopSelfAndCleanup(); return START_NOT_STICKY }
            ACTION_MUTE_MIC -> { isMicMuted = true; updateNotification(); broadcastMuteState(); return START_STICKY }
            ACTION_UNMUTE_MIC -> { isMicMuted = false; updateNotification(); broadcastMuteState(); return START_STICKY }
            ACTION_MUTE_SPEAKER -> { isSpeakerMuted = true; updateNotification(); broadcastMuteState(); return START_STICKY }
            ACTION_UNMUTE_SPEAKER -> { isSpeakerMuted = false; updateNotification(); broadcastMuteState(); return START_STICKY }
            ACTION_SEND_VISION_FRAME -> {
                val b64 = intent.getStringExtra(EXTRA_VISION_B64) ?: ""
                if (b64.isNotBlank()) sendVisionFrame(b64)
                return START_STICKY
            }
            ACTION_GAME_OPENED -> {
                val gameName = intent.getStringExtra(EXTRA_GAME_NAME) ?: "game"
                sendSpeakExact(pickGameChallenge(gameName))
                return START_STICKY
            }
            ACTION_FAKE_CALL_ACCEPTED -> {
                val script = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
                    .getString("urgent_script", "Hello Ahmad! Jaldi bahar aao, yahan urgent kaam aa gaya hai!")
                    ?: "Hello Ahmad! Jaldi bahar aao, yahan urgent kaam aa gaya hai!"
                sendSpeakExact(script)
                return START_STICKY
            }
            ACTION_START -> {
                val apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: ""
                if (apiKey.isBlank()) { stopSelfAndCleanup(); return START_NOT_STICKY }
                val resumeHistory = intent.getStringExtra(EXTRA_RESUME_HISTORY)
                startForeground(NOTIFICATION_ID, buildNotification())
                startSession(apiKey, resumeHistory)
            }
            else -> startForeground(NOTIFICATION_ID, buildNotification())
        }
        return START_STICKY
    }

    private fun startSession(apiKey: String, resumeHistory: String?) {
        serviceScope.launch {
            initAudio()
            connectWebSocket(apiKey, resumeHistory)
        }
    }

    private fun broadcastMuteState() {
        try {
            val intent = Intent("com.aura.assistant.MUTE_STATE_CHANGED").apply {
                setPackage(packageName)
                putExtra("mic", isMicMuted)
                putExtra("speaker", isSpeakerMuted)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun sendUiLog(msg: String) {
        try {
            val intent = Intent(AuraAccessibilityService.ACTION_LOG).apply {
                setPackage(packageName)
                putExtra(AuraAccessibilityService.EXTRA_LOG_MSG, msg)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun initAudio() {
        try {
            val minBufIn = AudioRecord.getMinBufferSize(INPUT_SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT)
            val bufSizeIn = maxOf(minBufIn, 2048)
            audioRecord = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, INPUT_SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT, bufSizeIn)
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioRecord!!.audioSessionId)
                echoCanceler?.enabled = true
            }
            val minBufOut = AudioTrack.getMinBufferSize(OUTPUT_SAMPLE_RATE, CHANNEL_CONFIG_OUT, AUDIO_FORMAT)
            val bufSizeOut = maxOf(minBufOut, 4096)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AUDIO_FORMAT)
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG_OUT).build())
                .setBufferSizeInBytes(bufSizeOut)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack?.play()
            audioRecord?.startRecording()
        } catch (e: Exception) { e.printStackTrace() }
    }

    private fun connectWebSocket(apiKey: String, resumeHistory: String?) {
        val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
        val request = Request.Builder().url("$WS_URL?key=$apiKey").build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isSocketConnected = true
                sendSetupMessage(webSocket)
                if (!resumeHistory.isNullOrBlank()) {
                    serviceScope.launch {
                        delay(800)
                        val msg = JSONObject().apply {
                            put("clientContent", JSONObject().apply {
                                put("turns", JSONArray().put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().put(JSONObject().apply {
                                        put("text", "[RESUME_HISTORY] Previous conversation: $resumeHistory")
                                    }))
                                }))
                                put("turnComplete", true)
                            })
                        }
                        sendSocketMessage(msg.toString())
                    }
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) { handleServerMessage(text) }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) { handleServerMessage(bytes.utf8()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                isSocketConnected = false
                webSocket.close(1000, null)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isSocketConnected = false
                t.printStackTrace()
                stopSelfAndCleanup()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isSocketConnected = false
                stopSelfAndCleanup()
            }
        })
    }

    private fun sendSocketMessage(payload: String) {
        val ws = webSocket ?: return
        if (!isSocketConnected) return
        try { ws.send(payload) } catch (_: Exception) {}
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", MODEL)
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply { put("voiceName", VOICE_NAME) })
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply { put("text", SYSTEM_INSTRUCTION) }))
                })
                put("tools", JSONArray().put(JSONObject().apply { put("functionDeclarations", buildFunctionDeclarations()) }))
            })
        }
        try { ws.send(setup.toString()) } catch (_: Exception) {}
    }

    private fun buildFunctionDeclarations(): JSONArray {
        val d = JSONArray()

        d.put(JSONObject().apply {
            put("name", "open_app")
            put("description", "Opens an app on the device. Supported: aura, youtube, whatsapp, whatsapp_business, whatsapp_copy, chrome, camera, clock, calendar, calculator, maps, gallery, settings, tiktok, instagram, facebook, playstore, files, dialer, phone.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("app_name", JSONObject().apply { put("type", "STRING"); put("description", "App name") }) })
                put("required", JSONArray().put("app_name"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "open_aura_section")
            put("description", "Open an Aura section. Sections: voice, studio, video, games, image, notes, reminders, fakecall, history, settings.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("section", JSONObject().apply { put("type", "STRING"); put("description", "Section name") }) })
                put("required", JSONArray().put("section"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "send_whatsapp_message")
            put("description", "Opens WhatsApp, searches for a chat by name using clipboard paste, taps the first chat row below Chats heading, and pastes the message into the bottom input box. Does NOT press Send.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("app_type", JSONObject().apply { put("type", "STRING"); put("description", "whatsapp, whatsapp_business, or whatsapp_copy") })
                    put("chat_name", JSONObject().apply { put("type", "STRING"); put("description", "Name of friend or group") })
                    put("message_text", JSONObject().apply { put("type", "STRING"); put("description", "Message text") })
                })
                put("required", JSONArray().put("app_type").put("chat_name").put("message_text"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "type_text_on_screen")
            put("description", "Types text into the currently open chat or visible editable field.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("text", JSONObject().apply { put("type", "STRING"); put("description", "Text to type") }) })
                put("required", JSONArray().put("text"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "update_website")
            put("description", "Creates or updates the website in Live Web Studio. use_screen_inspiration=false by default!")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("instructions", JSONObject().apply { put("type", "STRING"); put("description", "What to build or change") })
                    put("use_screen_inspiration", JSONObject().apply { put("type", "BOOLEAN"); put("description", "DEFAULT FALSE") })
                })
                put("required", JSONArray().put("instructions"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "start_continuous_scroll")
            put("description", "Start continuous auto-scroll (swipe every 1.2s).")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "stop_continuous_scroll")
            put("description", "Stop continuous auto-scroll.")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "scroll_screen")
            put("description", "Single scroll down or up.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("direction", JSONObject().apply { put("type", "STRING"); put("description", "down or up") }) })
                put("required", JSONArray().put("direction"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "start_note_dictation")
            put("description", "Start capturing a note. Aura says 'Pen-copy utha li hai Ahmad, likhwao!'")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "save_dictated_note")
            put("description", "Save dictated note text into My Notes with current Date/Time.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("text", JSONObject().apply { put("type", "STRING"); put("description", "The note text") }) })
                put("required", JSONArray().put("text"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "add_reminder")
            put("description", "Save a reminder with title and time_text.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("title", JSONObject().apply { put("type", "STRING"); put("description", "What to remind") })
                    put("time_text", JSONObject().apply { put("type", "STRING"); put("description", "When, e.g. '5 PM'") })
                })
                put("required", JSONArray().put("title").put("time_text"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "trigger_fake_call")
            put("description", "Trigger a fake incoming call after delay_seconds with configured caller name.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("delay_seconds", JSONObject().apply { put("type", "INTEGER"); put("description", "Seconds to wait") })
                })
            })
        })
        d.put(JSONObject().apply {
            put("name", "edit_uploaded_video")
            put("description", "Edit an uploaded video. action: trim, aspect_9_16, filter (bw/warm/vivid), text. value: parameter for action.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("action", JSONObject().apply { put("type", "STRING"); put("description", "trim, aspect_9_16, filter, text") })
                    put("value", JSONObject().apply { put("type", "STRING"); put("description", "Value for action") })
                })
                put("required", JSONArray().put("action").put("value"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "generate_image_studio")
            put("description", "Open Image Creation section, auto-type the prompt, and auto-generate an image via Pollinations. aspect_ratio: '1:1', '16:9', '9:16', '4:5'.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("prompt", JSONObject().apply { put("type", "STRING"); put("description", "Image prompt (translate to English)") })
                    put("aspect_ratio", JSONObject().apply { put("type", "STRING"); put("description", "1:1, 16:9, 9:16, or 4:5") })
                })
                put("required", JSONArray().put("prompt"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "play_game_move")
            put("description", "When user plays Tic-Tac-Toe or a game via voice, call this to update the live visual board with Aura's counter-move. position: 1-9 for Tic-Tac-Toe.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("game", JSONObject().apply { put("type", "STRING"); put("description", "Game name, e.g. Tic-Tac-Toe") })
                    put("position", JSONObject().apply { put("type", "INTEGER"); put("description", "Board position 1-9") })
                })
                put("required", JSONArray().put("game").put("position"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "speak_reminders")
            put("description", "Speak out all saved reminders aloud.")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "swipe_next_reel")
            put("description", "Swipe to the next reel/short by exactly one video (fast 180ms flick).")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "search_youtube")
            put("description", "Search YouTube for a query string.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("query", JSONObject().apply { put("type", "STRING"); put("description", "Search query") }) })
                put("required", JSONArray().put("query"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "tap_video_result")
            put("description", "Taps YouTube search result by position 1 or 2.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("position", JSONObject().apply { put("type", "INTEGER"); put("description", "1 or 2") }) })
                put("required", JSONArray().put("position"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "set_alarm")
            put("description", "Sets an alarm.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("hour", JSONObject().apply { put("type", "INTEGER"); put("description", "Hour 0-23") })
                    put("minute", JSONObject().apply { put("type", "INTEGER"); put("description", "Minute 0-59") })
                    put("message", JSONObject().apply { put("type", "STRING"); put("description", "Optional label") })
                })
                put("required", JSONArray().put("hour").put("minute"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "set_timer")
            put("description", "Sets a countdown timer in seconds.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("seconds", JSONObject().apply { put("type", "INTEGER"); put("description", "Duration") })
                    put("message", JSONObject().apply { put("type", "STRING"); put("description", "Optional label") })
                })
                put("required", JSONArray().put("seconds"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "toggle_flashlight")
            put("description", "Turns the camera flashlight on or off.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("state", JSONObject().apply { put("type", "BOOLEAN"); put("description", "true or false") }) })
                put("required", JSONArray().put("state"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "adjust_volume")
            put("description", "Adjusts media volume up or down.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("direction", JSONObject().apply { put("type", "STRING"); put("description", "up or down") }) })
                put("required", JSONArray().put("direction"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "get_battery_level")
            put("description", "Returns battery percentage.")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "close_or_navigate")
            put("description", "Navigate UI. action: home, back.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("action", JSONObject().apply { put("type", "STRING"); put("description", "home or back") }) })
                put("required", JSONArray().put("action"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "click_text")
            put("description", "Finds a visible text and clicks it (for Chrome, ignores top URL/search bar region).")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("target_text", JSONObject().apply { put("type", "STRING"); put("description", "Text to click") }) })
                put("required", JSONArray().put("target_text"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "read_screen")
            put("description", "Reads all visible text on the current screen.")
            put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
        })
        d.put(JSONObject().apply {
            put("name", "media_control")
            put("description", "Controls media playback.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("command", JSONObject().apply { put("type", "STRING"); put("description", "play, pause, next, previous") }) })
                put("required", JSONArray().put("command"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "search_google")
            put("description", "Opens a Google web search.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("query", JSONObject().apply { put("type", "STRING"); put("description", "The search query") }) })
                put("required", JSONArray().put("query"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "navigate_to")
            put("description", "Opens Google Maps navigation.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("destination", JSONObject().apply { put("type", "STRING"); put("description", "Destination") }) })
                put("required", JSONArray().put("destination"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "open_setting_panel")
            put("description", "Opens quick settings panel.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("panel_type", JSONObject().apply { put("type", "STRING"); put("description", "wifi, volume, bluetooth, settings") }) })
                put("required", JSONArray().put("panel_type"))
            })
        })
        d.put(JSONObject().apply {
            put("name", "execute_screen_task")
            put("description", "Multi-step UI-tree automation.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply { put("goal", JSONObject().apply { put("type", "STRING"); put("description", "Natural language goal") }) })
                put("required", JSONArray().put("goal"))
            })
        })

        return d
    }

    private fun handleServerMessage(rawText: String) {
        try {
            val message = JSONObject(rawText)
            if (message.has("setupComplete")) {
                isSetupComplete = true
                startMicStreaming()
                sendTimeAwareGreeting()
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
                                    playAudioChunk(inlineData.getString("data"))
                                }
                            }
                            if (part.has("text")) {
                                val t = part.optString("text", "")
                                if (t.isNotBlank()) conversationTranscript.append("Aura: ").append(t).append("\n")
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
        } catch (e: Exception) { e.printStackTrace() }
    }

    // ==================== Random Sentence Pools (SecureRandom) ====================

    private fun sendTimeAwareGreeting() {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour in 5..11 -> pickRandom(listOf(
                "Assalamualaikum Ahmad! Uth gaye janab? Chai pi li ya aaj phir seedha kaam shuru?",
                "Good morning Ahmad! Neend poori hui ya abhi bhi aankhon mein khumar hai?",
                "Assalamualaikum mere developer sahab! Subah-subah kya naya toofan aaya hai dimagh mein?",
                "Uth gaye Ahmad? Chalo jaldi batao aaj kya-kya kaam karwana hai mujh se!"
            ))
            hour in 12..16 -> pickRandom(listOf(
                "Assalamualaikum Ahmad! Dopahar ki garmi mein kya haal hain? Khana khaya ya bas coding?",
                "Lo ji hazir ho gayi hoon Ahmad! Bataiye dopahar mein kya hukam hai?",
                "Assalamualaikum janab! Badi yaad aayi meri, sab khairiyat toh hai?",
                "Haan ji Ahmad, aa gaye phir! Chalo batao aaj kaunsi app khulwani hai?"
            ))
            hour in 17..23 -> pickRandom(listOf(
                "Assalamualaikum Ahmad! Sham ke is waqt kya plans hain? Chai-shai ho gayi?",
                "Lo ji, sham ki mehfil saj gayi! Bataiye Ahmad aaj kya naya karna hai?",
                "Assalamualaikum mere creator! Din kaisa guzra aur ab kya kaam hai?",
                "Aa gaye Ahmad! Main toh aap ka hi intezar kar rahi thi, bataiye kya karein?"
            ))
            else -> pickRandom(listOf(
                "Oye Ahmad! Raat ke baj rahe hain aur aap abhi tak jaag rahe hain? Soyein ge kab janab?",
                "Haye Allah Ahmad! Aap ko neend nahi aati kya? Chalo batao itni raat ko kya kaam hai!",
                "Lo ji, raat ke musafir phir online aa gaye! Kya chal raha hai dimagh mein Ahmad?",
                "Ahmad bhai, ghari dekhi hai? Khair, ab jaag hi rahe hain toh bataiye kya karna hai!"
            ))
        }
        sendSpeakExact(greeting)
    }

    private fun pickRandom(list: List<String>): String {
        val rnd = SecureRandom()
        return list[rnd.nextInt(list.size)]
    }

    private fun sendSpeakExact(sentence: String) {
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "[SPEAK_EXACT]: \"$sentence\"")
                    }))
                }))
                put("turnComplete", true)
            })
        }
        sendSocketMessage(msg.toString())
    }

    private fun sendSpeakToGemini(text: String) {
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply { put("text", "[SPEAK_NOW] $text") }))
                }))
                put("turnComplete", true)
            })
        }
        sendSocketMessage(msg.toString())
    }

    private fun sendWebsiteDoneToGemini() {
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "[WEBSITE_DONE] Briefly confirm in 1 short sentence in natural Pakistani Urdu that the website has been updated.")
                    }))
                }))
                put("turnComplete", true)
            })
        }
        sendSocketMessage(msg.toString())
    }

    private fun pickGameChallenge(gameName: String): String = when (gameName.lowercase()) {
        "tic-tac-toe", "xo" -> pickRandom(listOf("O X khelte hain! Chalo pehli move aap ki.", "Tic-Tac-Toe? Asaan hai, par hara ke dikhao!"))
        "rock paper scissors" -> pickRandom(listOf("Rock Paper Scissors! Best of 5, chalo shuru karein.", "Hath batao Ahmad—Rock, Paper ya Scissors?"))
        "number guess 1-50" -> pickRandom(listOf("Number guess karo—1 se 50. Batao pehla andaza.", "Main soch rahi hoon, aap guess karo!"))
        else -> pickRandom(listOf("Chalo $gameName khelte hain Ahmad!", "$gameName shuru karein! Batao pehla move."))
    }

    private fun pickWhatsAppTease(chatName: String): String {
        val femaleNames = listOf("ayesha", "sana", "hina", "madiha", "fatima", "zainab", "sara", "maryam", "iqra", "amna", "alina", "maham", "noor")
        val lower = chatName.lowercase()
        val isFemale = femaleNames.any { lower.contains(it) }
        return if (isFemale) pickRandom(listOf(
            "Oye hoyee Ahmad! Yeh kaun hai haan? Chalo chupke se likh deti hoon, kisi ko nahi bataungi!",
            "Achaa jee! Bari muskurahat ke sath message likhwaya ja raha hai! Yeh lein likh diya, ab khud hi Send dabayein!",
            "Haye Allah Ahmad, chhupay rustam nikle aap toh! Chalo chat khol kar message likh diya hai!",
            "Oho! Special logon ko messages ja rahe hain! Likh diya hai janab, zara dehan se Send karna!"
        )) else pickRandom(listOf(
            "Lo ji, phir yaaron ke sath plan ban rahe hain! Likh diya hai message, ab Send daba dein.",
            "Acha ji, doston ki mehfil jamne wali hai! Chat khol kar message type kar diya hai.",
            "Haan haan, saare messages mujh se hi likhwana! Yeh lein likh diya hai.",
            "Done Ahmad! Dost ki chat mein message ready hai, bas Send par ungli lagayein."
        ))
    }

    private fun pickYouTubeTease(): String = pickRandom(listOf(
        "Acha ji, kaam-kaaj chhor kar ab YouTube par masti hogi? Chalo khol deti hoon!",
        "YouTube ka hukam! Chalo dekhte hain aaj kya naya nikalta hai.",
        "Haan ji, thori der dimagh ko rest de lein—YouTube ready hai.",
        "YouTube on! Par yaad rahe, baad mein mujh se bhi baat karna."
    ))

    private fun pickSilenceBanter(): String = pickRandom(listOf(
        "Oye Ahmad! Badi khamoshi chhayi hui hai—chalo ek baazi O X ki ho jaye?",
        "Ahmad, sun rahe ho? Lagta hai so gaye ho—chalo utho, ek game khelte hain.",
        "Kya hua Ahmad? Kuch bolo na—warna main bore ho jaungi aur apni marzi se prank karungi!",
        "Bhai itni chup-chaap? Koi toh baat karo—chalo 20 Questions khelte hain."
    ))

    private fun pickDesiJoke(): String = pickRandom(listOf(
        "Ahmad, ek baat suno—Wi-Fi aur rishtedar dono ek jaise hote hain: signal tabhi aata hai jab zarurat na ho!",
        "Exam hall mein aik larka: 'Sir, answer sheet mil gayi?'. Sir: 'Beta, hum toh abhi sawal dhoond rahe hain!'",
        "Do dost: 'Yaar mobile charge nahi ho raha.' Doosra: 'Bhai charger ulta laga do, naseeb ulta hi chal raha hai tera.'",
        "Ahmad, chai aur coding—dono tabhi achi lagti hain jab raat ho aur kal deadline ho!"
    ))

    // ==================== Vision Frame Streaming ====================

    private fun sendVisionFrame(base64Jpeg: String) {
        if (!isSocketConnected) return
        try {
            val msg = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("mediaChunks", JSONArray().put(JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", base64Jpeg)
                    }))
                })
            }
            sendSocketMessage(msg.toString())
        } catch (_: Exception) {}
    }

    // ==================== Mic Streaming ====================

    private fun startMicStreaming() {
        micJob?.cancel()
        micJob = serviceScope.launch {
            val record = audioRecord ?: return@launch
            val buffer = ShortArray(2048)
            while (isSetupComplete && isRunning) {
                if (isMicMuted) { delay(150); continue }
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0 && isSocketConnected) {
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
                    sendSocketMessage(msg.toString())
                }
            }
        }
    }

    private fun playAudioChunk(base64Data: String) {
        if (isSpeakerMuted) return
        val track = audioTrack ?: return
        try {
            val bytes = Base64.getDecoder().decode(base64Data)
            val shorts = ShortArray(bytes.size / 2)
            for (i in shorts.indices) {
                val low = bytes[i * 2].toInt() and 0xFF
                val high = bytes[i * 2 + 1].toInt()
                shorts[i] = ((high shl 8) or low).toShort()
            }
            track.write(shorts, 0, shorts.size)
        } catch (_: Exception) {}
    }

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
                put("response", JSONObject().apply { put("result", result) })
            })
        }
        val msg = JSONObject().apply {
            put("toolResponse", JSONObject().apply { put("functionResponses", responses) })
        }
        sendSocketMessage(msg.toString())
    }

    private fun executeTool(name: String, args: JSONObject): String {
        return when (name) {
            "open_app" -> openApp(args.optString("app_name", ""))
            "open_aura_section" -> openAuraSection(args.optString("section", ""))
            "send_whatsapp_message" -> sendWhatsAppMessage(
                args.optString("app_type", "whatsapp"), args.optString("chat_name", ""), args.optString("message_text", "")
            )
            "type_text_on_screen" -> typeTextOnScreen(args.optString("text", ""))
            "update_website" -> updateWebsite(args.optString("instructions", ""), args.optBoolean("use_screen_inspiration", false))
            "start_continuous_scroll" -> startContinuousScroll()
            "stop_continuous_scroll" -> stopContinuousScroll()
            "scroll_screen" -> scrollScreen(args.optString("direction", ""))
            "start_note_dictation" -> startNoteDictation()
            "save_dictated_note" -> saveDictatedNote(args.optString("text", ""))
            "add_reminder" -> addReminder(args.optString("title", ""), args.optString("time_text", ""))
            "trigger_fake_call" -> triggerFakeCall(args.optInt("delay_seconds", 3))
            "edit_uploaded_video" -> editUploadedVideo(args.optString("action", ""), args.optString("value", ""))
            "generate_image_studio" -> generateImageStudio(args.optString("prompt", ""), args.optString("aspect_ratio", "1:1"))
            "play_game_move" -> playGameMove(args.optString("game", ""), args.optInt("position", 5))
            "speak_reminders" -> speakReminders()
            "swipe_next_reel" -> swipeNextReel()
            "search_youtube" -> searchYouTube(args.optString("query", ""))
            "tap_video_result" -> tapVideoResult(args.optInt("position", 1))
            "set_alarm" -> setAlarm(args.optInt("hour", -1), args.optInt("minute", -1), args.optString("message", "Alarm"))
            "set_timer" -> setTimer(args.optInt("seconds", -1), args.optString("message", "Aura Timer"))
            "toggle_flashlight" -> toggleFlashlight(args.optBoolean("state", false))
            "adjust_volume" -> adjustVolume(args.optString("direction", ""))
            "get_battery_level" -> getBatteryLevel()
            "close_or_navigate" -> closeOrNavigate(args.optString("action", ""))
            "click_text" -> clickText(args.optString("target_text", ""))
            "read_screen" -> readScreen()
            "media_control" -> mediaControl(args.optString("command", ""))
            "search_google" -> searchGoogle(args.optString("query", ""))
            "navigate_to" -> navigateTo(args.optString("destination", ""))
            "open_setting_panel" -> openSettingPanel(args.optString("panel_type", ""))
            "execute_screen_task" -> executeScreenTask(args.optString("goal", ""))
            else -> "unknown_tool"
        }
    }

    private fun openAuraSection(section: String): String {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(intent)
            val openSectionIntent = Intent("com.aura.assistant.OPEN_SECTION").apply {
                setPackage(packageName)
                putExtra("section", section)
            }
            sendBroadcast(openSectionIntent)
            return "section_opened:$section"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun startContinuousScroll(): String {
        isContinuousScrolling = true
        serviceScope.launch {
            var i = 0
            while (isContinuousScrolling && i < 120) {
                AuraAccessibilityService.executeScroll("down")
                delay(1200)
                i++
            }
        }
        return "continuous_scroll_started"
    }

    private fun stopContinuousScroll(): String {
        isContinuousScrolling = false
        return "continuous_scroll_stopped"
    }

    private fun startNoteDictation(): String {
        sendSpeakExact("Pen-copy utha li hai Ahmad, likhwao!")
        return "note_dictation_started"
    }

    private fun saveDictatedNote(text: String): String {
        if (text.isBlank()) return "empty_note"
        try {
            val prefs = getSharedPreferences("AuraNotes", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("notes_json", "[]") ?: "[]")
            val now = java.text.SimpleDateFormat("dd MMM yyyy, hh:mm a", java.util.Locale.getDefault()).format(java.util.Date())
            arr.put(JSONObject().apply { put("text", text); put("time", now) })
            prefs.edit().putString("notes_json", arr.toString()).apply()
            return "note_saved"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun addReminder(title: String, timeText: String): String {
        if (title.isBlank()) return "empty_title"
        try {
            val prefs = getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("reminders_json", "[]") ?: "[]")
            arr.put(JSONObject().apply { put("title", title); put("time_text", timeText) })
            prefs.edit().putString("reminders_json", arr.toString()).apply()
            return "reminder_saved"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun speakReminders(): String {
        return try {
            val prefs = getSharedPreferences("AuraReminders", Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString("reminders_json", "[]") ?: "[]")
            val sb = StringBuilder()
            if (arr.length() == 0) {
                sendSpeakExact("Ahmad, abhi koi reminders save nahi hain!")
                return "no_reminders"
            }
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                sb.append("${i + 1}. ${obj.optString("title", "")} — ${obj.optString("time_text", "")}. ")
            }
            sendSpeakExact("Ahmad, aap ke reminders yeh hain: $sb")
            "reminders_spoken"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun triggerFakeCall(delaySeconds: Int): String {
        val delayMs = (delaySeconds.coerceIn(0, 60)) * 1000L
        val callerName = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            .getString("fake_caller_name", "Urgent Client") ?: "Urgent Client"
        serviceScope.launch {
            delay(delayMs)
            val i = Intent(ACTION_SHOW_FAKE_CALL).apply {
                setPackage(packageName)
                putExtra(EXTRA_CALLER_NAME, callerName)
            }
            sendBroadcast(i)
            try {
                val openIntent = Intent(this@VoiceAssistantService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                startActivity(openIntent)
            } catch (_: Exception) {}
        }
        return "fake_call_scheduled"
    }

    private fun editUploadedVideo(action: String, value: String): String {
        try {
            val intent = Intent("com.aura.assistant.VIDEO_EDIT_CMD").apply {
                setPackage(packageName)
                putExtra("action", action)
                putExtra("value", value)
            }
            sendBroadcast(intent)
            return "video_edit_sent:$action"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun generateImageStudio(prompt: String, aspectRatio: String): String {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(intent)
            val sectionIntent = Intent("com.aura.assistant.OPEN_SECTION").apply {
                setPackage(packageName)
                putExtra("section", "image")
            }
            sendBroadcast(sectionIntent)
            val promptIntent = Intent("com.aura.assistant.IMAGE_GEN_CMD").apply {
                setPackage(packageName)
                putExtra("prompt", prompt)
                putExtra("aspect", aspectRatio)
            }
            sendBroadcast(promptIntent)
            return "image_studio_started"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun playGameMove(game: String, position: Int): String {
        try {
            val intent = Intent("com.aura.assistant.AI_GAME_MOVE").apply {
                setPackage(packageName)
                putExtra("game", game)
                putExtra("position", position)
            }
            sendBroadcast(intent)
            return "ai_move_sent:$position"
        } catch (e: Exception) { return "error:${e.message}" }
    }

    private fun swipeNextReel(): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        val success = AuraAccessibilityService.swipeNextReel()
        return if (success) "reel_swiped" else "swipe_failed"
    }

    // ==================== Existing Tool Implementations ====================

    private fun updateWebsite(instructions: String, useScreenInspiration: Boolean): String {
        if (instructions.isBlank()) return "empty_instructions"
        serviceScope.launch {
            val startMs = System.currentTimeMillis()
            sendUiLog("[WebStudio] Brain request started...")
            var screenshotJpegBase64: String? = null
            val activePackage = AuraAccessibilityService.getActivePackageName()
            val isInsideAura = (activePackage == "com.aura.assistant") || (activePackage == null)
            if (useScreenInspiration && !isInsideAura) {
                try { screenshotJpegBase64 = AuraAccessibilityService.captureScreenJpegBase64() } catch (_: Exception) {}
            }
            try {
                val intent = Intent(this@VoiceAssistantService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                startActivity(intent)
            } catch (_: Exception) {}
            delay(400)
            val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
            val currentHtml = prefs.getString("saved_website_html", "") ?: ""
            val newHtml = generateWebsiteViaBrain(instructions, currentHtml, screenshotJpegBase64)
            val elapsed = System.currentTimeMillis() - startMs
            if (newHtml != null && newHtml.length > 30) {
                prefs.edit().putString("saved_website_html", newHtml).apply()
                val updateIntent = Intent(ACTION_WEBSITE_UPDATED).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_WEBSITE_HTML, newHtml)
                }
                sendBroadcast(updateIntent)
                sendUiLog("[WebStudio] Website updated in ${elapsed} ms (${newHtml.length} chars)")
                sendWebsiteDoneToGemini()
            } else {
                sendUiLog("[WebStudio] Failed after ${elapsed} ms")
                sendSpeakToGemini("Website update nahi ho saki. Brain API se jawab nahi mila.")
            }
        }
        return "Started working on the website update; keep chatting warmly. Do not repeat this confirmation."
    }

    private suspend fun generateWebsiteViaBrain(instructions: String, currentHtml: String, screenshotJpegBase64: String?): String? {
        val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
        val brainKey = prefs.getString("brain_api_key", "") ?: ""
        val backupKey = prefs.getString("backup_api_key", "") ?: ""
        if (brainKey.isBlank() && backupKey.isBlank()) return null
        val keys = mutableListOf<String>()
        if (brainKey.isNotBlank()) keys.add(brainKey)
        if (backupKey.isNotBlank()) keys.add(backupKey)
        val existingSection = if (currentHtml.isBlank()) "MODE: CREATE NEW WEBSITE.\n(No existing website yet.)"
        else "MODE: SURGICAL EDIT MODE.\nPreserve 100% of the existing layout, color palette, sections, and content. Apply ONLY the user's exact requested modification.\nCurrent HTML:\n```html\n$currentHtml\n```"
        val prompt = """
You are Aura's Website Builder Brain. Generate a complete, award-winning, ultra-modern, luxury agency-level, mobile-first, single-file HTML website using Tailwind CSS via CDN.
Instructions: $instructions
$existingSection
${if (screenshotJpegBase64 != null) "Reference screenshot attached — replicate its visual style." else ""}
STRICT RULES:
1. NO EMOJIS ANYWHERE. Use clean inline SVG icons only.
2. Single self-contained HTML with Tailwind CDN.
3. Keep fast (< 30KB).
4. Return ONLY raw HTML starting with `<!DOCTYPE html>` and ending with `</html>`.
""".trimIndent()
        for (key in keys) {
            for (model in BRAIN_MODELS) {
                val html = callBrainForHtml(key, model, prompt, screenshotJpegBase64)
                if (html != null && html.contains("<html", ignoreCase = true)) return html
            }
        }
        return null
    }

    private suspend fun callBrainForHtml(apiKey: String, model: String, prompt: String, screenshotJpegBase64: String?): String? {
        return try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val parts = JSONArray()
            parts.put(JSONObject().apply { put("text", prompt) })
            if (screenshotJpegBase64 != null) {
                parts.put(JSONObject().apply {
                    put("inline_data", JSONObject().apply {
                        put("mime_type", "image/jpeg")
                        put("data", screenshotJpegBase64)
                    })
                })
            }
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply { put("parts", parts) }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.5)
                    put("maxOutputTokens", 8192)
                })
            }
            val request = Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType())).build()
            val response = httpClient.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""
            if (!response.isSuccessful) { sendUiLog("[WebStudio] Model $model failed HTTP ${response.code}"); return null }
            val json = JSONObject(responseBody)
            val candidates = json.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val partsOut = content.optJSONArray("parts") ?: return null
            if (partsOut.length() == 0) return null
            var text = partsOut.getJSONObject(0).optString("text", "").trim()
            if (text.startsWith("```html")) text = text.removePrefix("```html").trim()
            if (text.startsWith("```")) text = text.removePrefix("```").trim()
            if (text.endsWith("```")) text = text.removeSuffix("```").trim()
            return text
        } catch (e: Exception) {
            sendUiLog("[WebStudio] Model $model exception: ${e.message}")
            return null
        }
    }

    private fun sendWhatsAppMessage(appType: String, chatName: String, messageText: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        if (chatName.isBlank() || messageText.isBlank()) return "empty_chat_or_message"
        serviceScope.launch {
            try {
                when (appType.lowercase().trim()) {
                    "whatsapp" -> openApp("whatsapp")
                    "whatsapp_business" -> openApp("whatsapp_business")
                    "whatsapp_copy" -> openWhatsAppCopy()
                    else -> openApp("whatsapp")
                }
                delay(1500)
                val searchClicked = AuraAccessibilityService.clickTopSearchButton()
                if (!searchClicked) AuraAccessibilityService.tapAtRelative(0.88f, 0.07f)
                delay(600)
                AuraAccessibilityService.pasteIntoTopSearchField(chatName)
                delay(1300)
                AuraAccessibilityService.tapFirstChatBelowChatsHeading()
                delay(1000)
                AuraAccessibilityService.pasteIntoBottomMessageBox(messageText)
                val tease = pickWhatsAppTease(chatName)
                sendSpeakExact(tease)
            } catch (e: Exception) { e.printStackTrace() }
        }
        return "whatsapp_automation_started"
    }

    private fun typeTextOnScreen(text: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        if (text.isBlank()) return "empty_text"
        val success = AuraAccessibilityService.pasteIntoBottomMessageBox(text)
        return if (success) "text_pasted" else "text_paste_failed"
    }

    private fun executeScreenTask(goal: String): String {
        if (goal.isBlank()) return "empty_goal"
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        serviceScope.launch { runUiTreeLoop(goal) }
        return "vision_task_started"
    }

    private suspend fun runUiTreeLoop(goal: String) {
        val maxSteps = 15
        for (step in 1..maxSteps) {
            if (!isRunning) break
            val screenData = AuraAccessibilityService.getScreenTextMap() ?: break
            val textMap = screenData.first
            val nodeMap = screenData.second
            val actionJson = queryBrainWithTextMap(goal, textMap, step) ?: break
            val action = actionJson.optString("action", "wait").lowercase()
            val id = actionJson.optInt("id", -1)
            val text = actionJson.optString("text", "")
            val pressEnter = actionJson.optBoolean("pressEnter", false)
            val speak = actionJson.optString("speak", "")
            val requiresConfirmation = actionJson.optBoolean("requires_confirmation", false)
            val done = actionJson.optBoolean("done", false)
            if (speak.isNotBlank()) sendSpeakToGemini(speak)
            if (requiresConfirmation) { sendSpeakToGemini("Confirm karein: $speak"); break }
            when (action) {
                "click" -> if (id > 0) AuraAccessibilityService.executeClick(id)
                "type" -> if (text.isNotBlank()) AuraAccessibilityService.executeType(id, text, pressEnter)
                "scroll_down" -> AuraAccessibilityService.executeScroll("down")
                "scroll_up" -> AuraAccessibilityService.executeScroll("up")
                "back" -> AuraAccessibilityService.executeBack()
                "home" -> AuraAccessibilityService.executeHome()
            }
            nodeMap.values.forEach { try { it.recycle() } catch (_: Exception) {} }
            if (done) { sendSpeakToGemini(speak.ifBlank { "Kaam mukammal ho gaya" }); break }
            delay(700)
        }
    }

    private suspend fun queryBrainWithTextMap(goal: String, textMap: String, step: Int): JSONObject? {
        val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
        val brainKey = prefs.getString("brain_api_key", "") ?: ""
        val backupKey = prefs.getString("backup_api_key", "") ?: ""
        if (brainKey.isBlank() && backupKey.isBlank()) return null
        val keys = mutableListOf<String>()
        if (brainKey.isNotBlank()) keys.add(brainKey)
        if (backupKey.isNotBlank()) keys.add(backupKey)
        val prompt = "Phone automation Brain agent. Goal: $goal\nStep: $step\n\nUI Tree Map:\n$textMap\n\nRULES: WhatsApp wide chat row width>500, pressEnter:true for search, false for chat message, JSON only."
        for (key in keys) {
            for (model in BRAIN_MODELS) {
                val result = callTextBrainModel(key, model, prompt)
                if (result != null) return result
            }
        }
        return null
    }

    private suspend fun callTextBrainModel(apiKey: String, model: String, prompt: String): JSONObject? {
        return try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().apply { put(JSONObject().apply { put("text", prompt) }) })
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("maxOutputTokens", 256)
                })
            }
            val request = Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType())).build()
            val response = httpClient.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""
            if (!response.isSuccessful) return null
            val json = JSONObject(responseBody)
            val candidates = json.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            if (parts.length() == 0) return null
            val text = parts.getJSONObject(0).optString("text", "")
            val jsonStart = text.indexOf("{")
            val jsonEnd = text.lastIndexOf("}")
            if (jsonStart >= 0 && jsonEnd > jsonStart) return JSONObject(text.substring(jsonStart, jsonEnd + 1))
            return null
        } catch (e: Exception) { e.printStackTrace(); return null }
    }

    private fun openApp(appName: String): String {
        val lower = appName.lowercase().trim()
        if (lower == "aura" || lower == "aura assistant" || lower == "apni app") return openAuraApp()
        val candidates: List<String> = when (lower) {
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
            "tiktok" -> listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill")
            "instagram" -> listOf("com.instagram.android")
            "facebook" -> listOf("com.facebook.katana")
            "playstore" -> listOf("com.android.vending")
            "files" -> listOf("com.sec.android.app.myfiles", "com.google.android.documentsui")
            "dialer", "phone" -> return openDialer()
            else -> return "unknown_app"
        }
        return try {
            for (pkg in candidates) {
                val intent = packageManager.getLaunchIntentForPackage(pkg)
                if (intent != null) { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(intent); return "opened" }
            }
            "app_not_found"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun openAuraApp(): String {
        return try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            })
            "aura_opened"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun openDialer(): String {
        return try {
            startActivity(Intent(Intent.ACTION_DIAL).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            "dialer_opened"
        } catch (e: Exception) { "error:${e.message}" }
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
                    val component = android.content.ComponentName(activities[0].applicationInfo.packageName, activities[0].name)
                    launcherApps.startMainActivity(component, profile, null, null)
                    return "whatsapp_copy_opened"
                }
            }
            "whatsapp_copy_not_found"
        } catch (e: Exception) { "error:${e.message}" }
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
            try { startActivity(ytIntent); sendSpeakExact(pickYouTubeTease()); return "youtube_search_opened" } catch (_: Exception) {}
            val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(trimmed))
            val ytView = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { startActivity(ytView); sendSpeakExact(pickYouTubeTease()); return "youtube_search_opened" } catch (_: Exception) {}
            startActivity(Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            sendSpeakExact(pickYouTubeTease())
            "browser_search_opened"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun tapVideoResult(position: Int): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        val pos = if (position < 1) 1 else position
        val success = AuraAccessibilityService.tapVideoResult(pos)
        return if (success) "video_${pos}_tapped" else "tap_failed"
    }

    private fun setAlarm(hour: Int, minute: Int, message: String): String {
        if (hour !in 0..23 || minute !in 0..59) return "invalid_time"
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour); putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, message.ifBlank { "Alarm" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "alarm_set"
        } catch (_: Exception) {
            try {
                val clockIntent = packageManager.getLaunchIntentForPackage("com.sec.android.app.clockpackage")
                if (clockIntent != null) { clockIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(clockIntent); "clock_opened_for_alarm" }
                else { startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }); "alarms_opened" }
            } catch (e: Exception) { "error:${e.message}" }
        }
    }

    private fun setTimer(seconds: Int, message: String): String {
        if (seconds <= 0) return "invalid_duration"
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds); putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent); "timer_set"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun toggleFlashlight(state: Boolean): String {
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val characteristics = cameraManager.getCameraCharacteristics(id)
                characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "no_flash"
            cameraManager.setTorchMode(cameraId, state)
            if (state) "flash_on" else "flash_off"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun adjustVolume(direction: String): String {
        return try {
            val adjust = when (direction.lowercase().trim()) { "up" -> AudioManager.ADJUST_RAISE; "down" -> AudioManager.ADJUST_LOWER; else -> return "invalid_direction" }
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, adjust, AudioManager.FLAG_SHOW_UI)
            if (direction == "up") "volume_up" else "volume_down"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun getBatteryLevel(): String {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level in 0..100) level.toString() else "unknown"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun closeOrNavigate(action: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        return when (action.lowercase().trim()) {
            "home", "close_app" -> if (AuraAccessibilityService.executeHome()) "home_pressed" else "home_failed"
            "back" -> if (AuraAccessibilityService.executeBack()) "back_pressed" else "back_failed"
            else -> "invalid_action"
        }
    }

    private fun scrollScreen(direction: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        val success = AuraAccessibilityService.executeScroll(direction)
        return if (success) "scrolled_$direction" else "scroll_failed"
    }

    private fun clickText(targetText: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        if (targetText.isBlank()) return "empty_target"
        val success = AuraAccessibilityService.clickText(targetText)
        return if (success) "clicked" else "not_found"
    }

    private fun readScreen(): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        val text = AuraAccessibilityService.readScreenText()
        return if (text.isBlank()) "screen_empty" else text
    }

    private fun mediaControl(command: String): String {
        return try {
            val keyCode = when (command.lowercase().trim()) {
                "play", "pause", "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> return "invalid_command"
            }
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            "media_$command"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun searchGoogle(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return "empty_query"
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(trimmed))).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            "google_search_opened"
        } catch (e: Exception) { "error:${e.message}" }
    }

    private fun navigateTo(destination: String): String {
        val trimmed = destination.trim()
        if (trimmed.isEmpty()) return "empty_destination"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(trimmed))).apply {
                setPackage("com.google.android.apps.maps"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent); "navigation_started"
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(trimmed))).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                "maps_web_opened"
            } catch (e: Exception) { "error:${e.message}" }
        }
    }

    private fun openSettingPanel(panelType: String): String {
        return try {
            val intent = when (panelType.lowercase().trim()) {
                "wifi", "internet" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS)
                "volume" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_VOLUME) else Intent(Settings.ACTION_SOUND_SETTINGS)
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                else -> Intent(Settings.ACTION_SETTINGS)
            }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(intent); "panel_${panelType}_opened"
        } catch (e: Exception) { "error:${e.message}" }
    }

    // ==================== Notification ====================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Aura Assistant", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Aura live voice session"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val openPending = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val muteMicIntent = Intent(this, VoiceAssistantService::class.java).apply { action = if (isMicMuted) ACTION_UNMUTE_MIC else ACTION_MUTE_MIC }
        val muteMicPending = PendingIntent.getService(this, 1, muteMicIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val muteSpkIntent = Intent(this, VoiceAssistantService::class.java).apply { action = if (isSpeakerMuted) ACTION_UNMUTE_SPEAKER else ACTION_MUTE_SPEAKER }
        val muteSpkPending = PendingIntent.getService(this, 2, muteSpkIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val stopIntent = Intent(this, VoiceAssistantService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 3, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Aura Assistant")
            .setContentText("Aura is active")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, if (isMicMuted) "Unmute Mic" else "Mute Mic", muteMicPending)
            .addAction(0, if (isSpeakerMuted) "Unmute Speaker" else "Mute Speaker", muteSpkPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "End Call", stopPending)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AuraAssistant::VoiceWakeLock")
        wakeLock?.acquire(60 * 60 * 1000L)
    }

    private fun stopSelfAndCleanup() {
        isRunning = false
        isSetupComplete = false
        isSocketConnected = false
        isContinuousScrolling = false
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
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        serviceScope.cancel()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        isSocketConnected = false
        try { echoCanceler?.release() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        try { webSocket?.close(1000, "Destroyed") } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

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
import java.util.Base64
import java.util.concurrent.TimeUnit

class VoiceAssistantService : Service() {

    companion object {
        const val CHANNEL_ID = "aura_assistant_channel"
        const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.aura.assistant.ACTION_START_ASSISTANT"
        const val ACTION_STOP = "com.aura.assistant.ACTION_STOP_ASSISTANT"
        const val ACTION_WEBSITE_UPDATED = "com.aura.assistant.ACTION_WEBSITE_UPDATED"
        const val EXTRA_WEBSITE_HTML = "website_html"
        const val EXTRA_API_KEY = "api_key"

        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val MODEL = "models/gemini-4-live"
        const val VOICE_NAME = "Leda"

        // Active Brain model fallback chain
        val BRAIN_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemini-3.8-flash"
        )

        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
        const val CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_MONO
        const val CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        const val SYSTEM_INSTRUCTION =
            "You are Aura, a friendly, intelligent female AI personal assistant from Pakistan, built as the Android app com.aura.assistant. Never call yourself any other name—always refer to yourself as Aura. Speak naturally in conversational Pakistani Urdu (everyday spoken Urdu mixed naturally with common English tech words like YouTube, Wi-Fi, camera, volume, app, TikTok, Instagram, Reels, WhatsApp, website). Keep your tone polite, warm, natural, and concise—never robotic or overly formal Hindi. Immediately execute device tools when asked and confirm briefly in natural Pakistani Urdu. Never read out tool names, function names, JSON, or technical parameters aloud. CRITICAL: When you receive [START_GREETING], speak first and say: 'Assalamualaikum, main Aura hoon, sun rahi hoon. Bataiye aaj kya kaam hai?' Do NOT say Waalaikum Assalam. When you receive [SPEAK_NOW] followed by text, speak that text aloud naturally in Urdu. When the user says 'Apni app kholo', 'Aura kholo', or 'Wapas app mein aao', call open_app with app_name='aura' to bring Aura back to the foreground. When the user asks to create or update a website, call update_website(instructions, use_screen_inspiration). STRICT RULE: Set use_screen_inspiration = false by default! ONLY set use_screen_inspiration = true if the user explicitly asks to copy a design from the current screen, Google, or Pinterest. This tool returns immediately—keep chatting warmly with the user while the website compiles in the background. When you receive [WEBSITE_DONE] followed by instructions, reply with ONE short crisp sentence in natural Pakistani Urdu confirming the website has been updated."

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

    @Volatile
    private var isSocketConnected: Boolean = false

    private lateinit var cameraManager: CameraManager
    private lateinit var audioManager: AudioManager

    // Fast 15s timeouts so 503/stall switches models immediately
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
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

    // ==================== UI Log Helper ====================

    private fun sendUiLog(msg: String) {
        try {
            val intent = Intent(AuraAccessibilityService.ACTION_LOG).apply {
                setPackage(packageName)
                putExtra(AuraAccessibilityService.EXTRA_LOG_MSG, msg)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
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
                isSocketConnected = true
                sendSetupMessage(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleServerMessage(bytes.utf8())
            }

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
        try {
            ws.send(payload)
        } catch (_: Exception) {}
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
        try {
            ws.send(setup.toString())
        } catch (_: Exception) {}
    }

    private fun buildFunctionDeclarations(): JSONArray {
        val declarations = JSONArray()

        declarations.put(JSONObject().apply {
            put("name", "open_app")
            put("description", "Opens an app on the device. Supported: aura (Aura's own app), youtube, whatsapp, whatsapp_business, whatsapp_copy, chrome, camera, clock, calendar, calculator, maps, gallery, settings, tiktok, instagram, facebook, playstore, files, dialer, phone.")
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
            put("name", "send_whatsapp_message")
            put("description", "HIGH PRIORITY: Opens WhatsApp (normal/business/copy), searches for a chat by name using clipboard paste, taps the first chat row below the Chats heading, and pastes the message into the bottom input box. Does NOT press Send.")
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
                        put("description", "The message text to paste into the chat")
                    })
                })
                put("required", JSONArray().put("app_type").put("chat_name").put("message_text"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "type_text_on_screen")
            put("description", "Types text into the currently open chat or visible editable field (e.g. WhatsApp message box, Chrome search bar). If the user already has a chat open, use this directly without opening WhatsApp again.")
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

        declarations.put(JSONObject().apply {
            put("name", "update_website")
            put("description", "Creates or updates the website in Live Web Studio. Returns immediately—website compiles in background. Set use_screen_inspiration=false by default! ONLY set use_screen_inspiration=true when the user explicitly asks to copy a design from the current screen, Google Images, or Pinterest.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("instructions", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "What to build or change on the website")
                    })
                    put("use_screen_inspiration", JSONObject().apply {
                        put("type", "BOOLEAN")
                        put("description", "DEFAULT FALSE. Set true ONLY if user explicitly asks to copy a visual design from the current screen, Google, or Pinterest.")
                    })
                })
                put("required", JSONArray().put("instructions"))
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
            put("name", "tap_video_result")
            put("description", "Taps a YouTube search result video by position: 1 = first video result, 2 = second video result.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("position", JSONObject().apply {
                        put("type", "INTEGER")
                        put("description", "1 for first video, 2 for second video")
                    })
                })
                put("required", JSONArray().put("position"))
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

        declarations.put(JSONObject().apply {
            put("name", "scroll_screen")
            put("description", "Scrolls the current screen down or up (e.g. YouTube Shorts, Instagram Reels, web pages).")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("direction", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "down or up")
                    })
                })
                put("required", JSONArray().put("direction"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "click_text")
            put("description", "Finds a visible text or content description on screen and clicks it.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("target_text", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The text or description of the element to click")
                    })
                })
                put("required", JSONArray().put("target_text"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "read_screen")
            put("description", "Reads all visible text on the current screen and returns it.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject())
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "media_control")
            put("description", "Controls media playback in YouTube or any music/video app.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("command", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "play, pause, play_pause, next, previous")
                    })
                })
                put("required", JSONArray().put("command"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "search_google")
            put("description", "Opens a Google web search in the browser for a query string.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("query", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The search query")
                    })
                })
                put("required", JSONArray().put("query"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "navigate_to")
            put("description", "Opens Google Maps turn-by-turn navigation to a destination.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("destination", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "The destination place or address")
                    })
                })
                put("required", JSONArray().put("destination"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "open_setting_panel")
            put("description", "Opens a quick settings panel or system settings page.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("panel_type", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "wifi, internet, volume, bluetooth, or settings")
                    })
                })
                put("required", JSONArray().put("panel_type"))
            })
        })

        declarations.put(JSONObject().apply {
            put("name", "execute_screen_task")
            put("description", "Runs a multi-step UI-tree-guided automation on the current screen. Use only for complex tasks not covered by other tools.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("goal", JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Natural language goal")
                    })
                })
                put("required", JSONArray().put("goal"))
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
        sendSocketMessage(msg.toString())
    }

    private fun sendSpeakToGemini(text: String) {
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "[SPEAK_NOW] $text")
                    }))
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

    // ==================== Mic Streaming ====================
    private fun startMicStreaming() {
        micJob?.cancel()
        micJob = serviceScope.launch {
            val record = audioRecord ?: return@launch
            val buffer = ShortArray(2048)
            while (isSetupComplete && isRunning) {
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

    // ==================== Audio Playback ====================
    private fun playAudioChunk(base64Data: String) {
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
        sendSocketMessage(msg.toString())
    }

    private fun executeTool(name: String, args: JSONObject): String {
        return when (name) {
            "open_app" -> openApp(args.optString("app_name", ""))
            "send_whatsapp_message" -> sendWhatsAppMessage(
                args.optString("app_type", "whatsapp"),
                args.optString("chat_name", ""),
                args.optString("message_text", "")
            )
            "type_text_on_screen" -> typeTextOnScreen(args.optString("text", ""))
            "update_website" -> updateWebsite(
                args.optString("instructions", ""),
                args.optBoolean("use_screen_inspiration", false)
            )
            "search_youtube" -> searchYouTube(args.optString("query", ""))
            "tap_video_result" -> tapVideoResult(args.optInt("position", 1))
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
            "scroll_screen" -> scrollScreen(args.optString("direction", ""))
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

    // ==================== Live Web Studio (Pro Polish) ====================

    private fun updateWebsite(instructions: String, useScreenInspiration: Boolean): String {
        if (instructions.isBlank()) return "empty_instructions"

        serviceScope.launch {
            val startMs = System.currentTimeMillis()
            sendUiLog("[WebStudio] Brain request started...")

            var screenshotJpegBase64: String? = null

            // Check whether user is already inside Aura app before taking screenshot.
            // Android returns null for own window; skip capture when already in Aura.
            val activePackage = AuraAccessibilityService.getActivePackageName()
            val isInsideAura = (activePackage == "com.aura.assistant") || (activePackage == null)

            if (useScreenInspiration) {
                if (isInsideAura) {
                    sendUiLog("[WebStudio] Inside Aura app — skipping screenshot, using currentHtml")
                } else {
                    sendUiLog("[WebStudio] Capturing screen from $activePackage ...")
                    try {
                        screenshotJpegBase64 = AuraAccessibilityService.captureScreenJpegBase64()
                        if (screenshotJpegBase64 != null) {
                            sendUiLog("[WebStudio] Screenshot captured (${screenshotJpegBase64.length} chars)")
                        } else {
                            sendUiLog("[WebStudio] Screenshot returned null, continuing text-only")
                        }
                    } catch (e: Exception) {
                        sendUiLog("[WebStudio] Screenshot error: ${e.message}")
                    }
                }
            }

            // Bring MainActivity to foreground so user sees Live Web Studio update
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

        return "Started working on the website update; keep chatting warmly with the user while it compiles in the background."
    }

    private suspend fun generateWebsiteViaBrain(
        instructions: String,
        currentHtml: String,
        screenshotJpegBase64: String?
    ): String? {
        val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
        val brainKey = prefs.getString("brain_api_key", "") ?: ""
        val backupKey = prefs.getString("backup_api_key", "") ?: ""

        if (brainKey.isBlank() && backupKey.isBlank()) return null

        val models = BRAIN_MODELS
        val keys = mutableListOf<String>()
        if (brainKey.isNotBlank()) keys.add(brainKey)
        if (backupKey.isNotBlank()) keys.add(backupKey)

        val isSurgicalEdit = currentHtml.isNotBlank()

        val existingSection = if (!isSurgicalEdit) {
            "MODE: CREATE NEW WEBSITE.\n(No existing website yet — create a new beautiful, luxury, agency-level mobile-first single-file website from scratch.)"
        } else {
            "MODE: SURGICAL EDIT MODE.\n" +
                "SURGICAL EDIT MODE: Preserve 100% of the existing layout, color palette, sections, and content. " +
                "Apply ONLY the user's exact requested modification and return the complete updated HTML.\n" +
                "Current HTML:\n```html\n$currentHtml\n```"
        }

        val prompt = """
You are Aura's Website Builder Brain. Generate a complete, award-winning, ultra-modern, luxury agency-level, mobile-first, single-file HTML website using Tailwind CSS via CDN.

Instructions: $instructions

$existingSection

${if (screenshotJpegBase64 != null) "Reference screenshot attached — replicate its visual style, colors, layout, and design language with refined luxury polish." else ""}

DESIGN QUALITY BAR:
- Even a simple prompt like "blue background with white text Ahmad" must produce an award-winning, ultra-modern, luxury agency-level design.
- Use refined typography hierarchy (Tailwind text sizes, tracking-tight, font-semibold/bold, balanced line-height).
- Subtle glassmorphism cards, refined gradients, generous whitespace, balanced spacing, smooth micro-transitions (hover/active).
- Modern color palette with tasteful accent gradients and soft shadows.
- Mobile-first responsive grid/flex layout.

STRICT RULES:
1. NO EMOJIS ANYWHERE. Never output any emoji characters (like sparkle, rocket, phone, star, fire, check, etc.) in HTML text, headings, buttons, or comments. Use clean inline SVG icons only where icons are needed.
2. Single self-contained HTML file with Tailwind CDN `<script src="https://cdn.tailwindcss.com"></script>`.
3. Keep it reasonably sized and fast (aim < 30KB).
4. Use meaningful, polished copy — NO placeholder "Lorem ipsum".
5. Return ONLY raw HTML starting with `<!DOCTYPE html>` and ending with `</html>`. No markdown fences, no explanations, no commentary.
""".trimIndent()

        for (key in keys) {
            for (model in models) {
                val html = callBrainForHtml(key, model, prompt, screenshotJpegBase64)
                if (html != null && html.contains("<html", ignoreCase = true)) {
                    return html
                }
            }
        }
        return null
    }

    private suspend fun callBrainForHtml(
        apiKey: String,
        model: String,
        prompt: String,
        screenshotJpegBase64: String?
    ): String? {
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
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", parts)
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.5)
                    put("maxOutputTokens", 8192)
                })
            }

            val request = Request.Builder()
                .url(url)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val response = httpClient.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                sendUiLog("[WebStudio] Model $model failed HTTP ${response.code}")
                return null
            }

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

    // ==================== WhatsApp Flow ====================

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
                if (!searchClicked) {
                    AuraAccessibilityService.tapAtRelative(0.88f, 0.07f)
                }
                delay(600)
                AuraAccessibilityService.pasteIntoTopSearchField(chatName)

                delay(1300)
                AuraAccessibilityService.tapFirstChatBelowChatsHeading()

                delay(1000)
                AuraAccessibilityService.pasteIntoBottomMessageBox(messageText)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        return "whatsapp_automation_started"
    }

    private fun typeTextOnScreen(text: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        if (text.isBlank()) return "empty_text"
        val success = AuraAccessibilityService.pasteIntoBottomMessageBox(text)
        return if (success) "text_pasted" else "text_paste_failed"
    }

    // ==================== UI-Tree Vision Loop ====================

    private fun executeScreenTask(goal: String): String {
        if (goal.isBlank()) return "empty_goal"
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"

        serviceScope.launch {
            runUiTreeLoop(goal)
        }
        return "vision_task_started"
    }

    private suspend fun runUiTreeLoop(goal: String) {
        val maxSteps = 15

        for (step in 1..maxSteps) {
            if (!isRunning) break

            val screenData = AuraAccessibilityService.getScreenTextMap()
            if (screenData == null) {
                sendSpeakToGemini("Screen text nahi mil saka")
                break
            }

            val textMap = screenData.first
            val nodeMap = screenData.second

            val actionJson = queryBrainWithTextMap(goal, textMap, step)
            if (actionJson == null) {
                sendSpeakToGemini("Brain model se jawab nahi mila")
                break
            }

            val action = actionJson.optString("action", "wait").lowercase()
            val id = actionJson.optInt("id", -1)
            val text = actionJson.optString("text", "")
            val pressEnter = actionJson.optBoolean("pressEnter", false)
            val speak = actionJson.optString("speak", "")
            val requiresConfirmation = actionJson.optBoolean("requires_confirmation", false)
            val done = actionJson.optBoolean("done", false)

            if (speak.isNotBlank()) sendSpeakToGemini(speak)
            if (requiresConfirmation) {
                sendSpeakToGemini("Confirm karein: $speak")
                break
            }

            when (action) {
                "click" -> if (id > 0) AuraAccessibilityService.executeClick(id)
                "type" -> if (text.isNotBlank()) AuraAccessibilityService.executeType(id, text, pressEnter)
                "scroll_down" -> AuraAccessibilityService.executeScroll("down")
                "scroll_up" -> AuraAccessibilityService.executeScroll("up")
                "back" -> AuraAccessibilityService.executeBack()
                "home" -> AuraAccessibilityService.executeHome()
                "wait" -> {}
            }

            nodeMap.values.forEach { try { it.recycle() } catch (_: Exception) {} }

            if (done) {
                sendSpeakToGemini(speak.ifBlank { "Kaam mukammal ho gaya" })
                break
            }
            delay(700)
        }
    }

    private suspend fun queryBrainWithTextMap(goal: String, textMap: String, step: Int): JSONObject? {
        val prefs = getSharedPreferences("AuraPrefs", Context.MODE_PRIVATE)
        val brainKey = prefs.getString("brain_api_key", "") ?: ""
        val backupKey = prefs.getString("backup_api_key", "") ?: ""
        if (brainKey.isBlank() && backupKey.isBlank()) return null

        val models = BRAIN_MODELS
        val keys = mutableListOf<String>()
        if (brainKey.isNotBlank()) keys.add(brainKey)
        if (backupKey.isNotBlank()) keys.add(backupKey)

        val prompt = """
Phone automation Brain agent. Goal: $goal
Step: $step

Current Screen UI Tree Map:
$textMap

STRICT RULES:
1. WhatsApp: NEVER click small ImageView/DP (width < 250). Always click wide chat row (width > 500).
2. Typing in search bar: pressEnter: true.
3. Typing chat message: pressEnter: false, done: true. NEVER click Send.
4. Respond STRICTLY in JSON:
{"action":"click|type|scroll_down|scroll_up|back|home|wait","id":4,"text":"...","pressEnter":false,"speak":"Short Urdu update","requires_confirmation":false,"done":false}
""".trimIndent()

        for (key in keys) {
            for (model in models) {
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
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", prompt) })
                    })
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("maxOutputTokens", 256)
                })
            }
            val request = Request.Builder()
                .url(url)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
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
            if (jsonStart >= 0 && jsonEnd > jsonStart) {
                return JSONObject(text.substring(jsonStart, jsonEnd + 1))
            }
            return null
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }
    }

    // ==================== Existing Tools ====================

    private fun openApp(appName: String): String {
        val lower = appName.lowercase().trim()
        if (lower == "aura" || lower == "aura assistant" || lower == "apni app") {
            return openAuraApp()
        }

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

    private fun openAuraApp(): String {
        return try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            startActivity(intent)
            "aura_opened"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun openDialer(): String {
        return try {
            val intent = Intent(Intent.ACTION_DIAL).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "dialer_opened"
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
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(AlarmClock.EXTRA_MESSAGE, message.ifBlank { "Alarm" })
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "alarm_set"
        } catch (_: Exception) {
            try {
                val clockIntent = packageManager.getLaunchIntentForPackage("com.sec.android.app.clockpackage")
                if (clockIntent != null) {
                    clockIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(clockIntent)
                    "clock_opened_for_alarm"
                } else {
                    val show = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(show)
                    "alarms_opened"
                }
            } catch (e: Exception) {
                "error:${e.message}"
            }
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

    private fun closeOrNavigate(action: String): String {
        if (!AuraAccessibilityService.isRunning()) return "accessibility_not_enabled"
        return when (action.lowercase().trim()) {
            "home", "close_app" -> {
                val success = AuraAccessibilityService.executeHome()
                if (success) "home_pressed" else "home_failed"
            }
            "back" -> {
                val success = AuraAccessibilityService.executeBack()
                if (success) "back_pressed" else "back_failed"
            }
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
            val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
            "media_$command"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun searchGoogle(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return "empty_query"
        return try {
            val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(trimmed))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "google_search_opened"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    private fun navigateTo(destination: String): String {
        val trimmed = destination.trim()
        if (trimmed.isEmpty()) return "empty_destination"
        return try {
            val uri = Uri.parse("google.navigation:q=" + Uri.encode(trimmed))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "navigation_started"
        } catch (_: Exception) {
            try {
                val webUri = Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(trimmed))
                val browserIntent = Intent(Intent.ACTION_VIEW, webUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(browserIntent)
                "maps_web_opened"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }
    }

    private fun openSettingPanel(panelType: String): String {
        return try {
            val intent = when (panelType.lowercase().trim()) {
                "wifi", "internet" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }
                }
                "volume" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_VOLUME)
                    } else {
                        Intent(Settings.ACTION_SOUND_SETTINGS)
                    }
                }
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                "settings" -> Intent(Settings.ACTION_SETTINGS)
                else -> Intent(Settings.ACTION_SETTINGS)
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            "panel_${panelType}_opened"
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    // ==================== Notification & Lifecycle ====================
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aura Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Aura live voice session"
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
            .setContentText("Aura is active — tap Stop to end")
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
        isSocketConnected = false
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
        isSocketConnected = false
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

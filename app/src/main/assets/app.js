(function () {
    'use strict';

    // ==================== Constants ====================
    const WS_URL = 'wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent';
    const MODEL = 'models/gemini-4-live';
    const VOICE_NAME = 'Leda';
    const SYSTEM_INSTRUCTION = 'You are a friendly, intelligent female AI personal assistant from Pakistan. Speak naturally in conversational Pakistani Urdu (everyday spoken Urdu mixed naturally with common English tech words like YouTube, Wi-Fi, camera, volume, app). Keep your tone polite, warm, natural, and concise—never robotic or overly formal Hindi. Immediately execute device tools when asked and confirm briefly in natural Pakistani Urdu.';

    const INPUT_SAMPLE_RATE = 16000;
    const OUTPUT_SAMPLE_RATE = 24000;

    // ==================== DOM Elements ====================
    const apiKeyInput = document.getElementById('apiKeyInput');
    const saveKeyBtn = document.getElementById('saveKeyBtn');
    const statusDot = document.getElementById('statusDot');
    const orb = document.getElementById('orb');
    const ring1 = document.getElementById('ring1');
    const ring2 = document.getElementById('ring2');
    const statusText = document.getElementById('statusText');
    const toggleBtn = document.getElementById('toggleBtn');
    const debugLog = document.getElementById('debugLog');

    // ==================== State ====================
    let ws = null;
    let isRunning = false;
    let audioContext = null;
    let mediaStream = null;
    let sourceNode = null;
    let processorNode = null;
    let inputSampleRate = 48000;
    let isSetupComplete = false;
    let audioQueue = [];
    let isPlaying = false;
    let playbackContext = null;
    let micStarted = false;

    // ==================== Debug Log ====================
    function log(msg, type) {
        debugLog.classList.add('visible');
        const line = document.createElement('div');
        line.className = 'log-line' + (type === 'error' ? ' log-error' : type === 'ok' ? ' log-ok' : '');
        line.textContent = '[' + new Date().toLocaleTimeString() + '] ' + msg;
        debugLog.appendChild(line);
        debugLog.scrollTop = debugLog.scrollHeight;
        while (debugLog.children.length > 50) {
            debugLog.removeChild(debugLog.firstChild);
        }
    }

    // ==================== API Key Management ====================
    function loadApiKey() {
        const saved = localStorage.getItem('aura_api_key');
        if (saved) {
            apiKeyInput.value = saved;
        }
    }

    function saveApiKey() {
        const key = apiKeyInput.value.trim();
        if (!key) {
            setStatus('API key khali hai', 'error');
            return;
        }
        localStorage.setItem('aura_api_key', key);
        setStatus('API key save ho gayi', 'active');
        log('API key saved', 'ok');
        setTimeout(() => {
            if (isRunning) {
                setStatus('Sun rahi hoon...', 'active');
            } else {
                setStatus('Tap Start to begin', '');
            }
        }, 1500);
    }

    // ==================== UI Helpers ====================
    function setStatus(text, mode) {
        statusText.textContent = text;
        statusText.className = 'status-text' + (mode === 'active' ? ' active' : '');
    }

    function setDot(mode) {
        statusDot.className = 'status-dot' + (mode ? ' ' + mode : '');
    }

    function setOrbState(state) {
        orb.className = 'orb ' + state;
        ring1.classList.toggle('active', state === 'listening' || state === 'speaking');
        ring2.classList.toggle('active', state === 'listening' || state === 'speaking');
    }

    function setButtonState(running) {
        isRunning = running;
        toggleBtn.textContent = running ? 'Stop Assistant' : 'Start Assistant';
        toggleBtn.classList.toggle('running', running);
    }

    // ==================== Audio Input (16kHz PCM) ====================
    async function startAudioCapture() {
        if (micStarted) return;
        micStarted = true;
        try {
            log('Requesting microphone...', 'ok');
            mediaStream = await navigator.mediaDevices.getUserMedia({
                audio: {
                    channelCount: 1,
                    sampleRate: INPUT_SAMPLE_RATE,
                    echoCancellation: true,
                    noiseSuppression: true,
                    autoGainControl: true
                }
            });
            log('Microphone acquired', 'ok');

            audioContext = new (window.AudioContext || window.webkitAudioContext)();
            inputSampleRate = audioContext.sampleRate;
            await audioContext.resume();
            log('AudioContext resumed, rate=' + inputSampleRate, 'ok');

            sourceNode = audioContext.createMediaStreamSource(mediaStream);
            const bufferSize = 4096;
            processorNode = audioContext.createScriptProcessor(bufferSize, 1, 1);

            processorNode.onaudioprocess = function (event) {
                if (!ws || ws.readyState !== WebSocket.OPEN || !isSetupComplete) return;

                const inputData = event.inputBuffer.getChannelData(0);
                const downsampled = downsample(inputData, inputSampleRate, INPUT_SAMPLE_RATE);
                const pcm16 = floatTo16BitPCM(downsampled);
                const base64 = arrayBufferToBase64(pcm16.buffer);

                const message = {
                    realtimeInput: {
                        audio: {
                            data: base64,
                            mimeType: 'audio/pcm;rate=16000'
                        }
                    }
                };
                ws.send(JSON.stringify(message));
            };

            sourceNode.connect(processorNode);
            processorNode.connect(audioContext.destination);
            log('Mic pipeline started', 'ok');
        } catch (err) {
            console.error('Audio capture error:', err);
            log('Mic error: ' + err.message, 'error');
            setStatus('Microphone nahi mila', 'error');
            stopAssistant();
        }
    }

    function downsample(buffer, fromRate, toRate) {
        if (fromRate === toRate) return buffer;
        const ratio = fromRate / toRate;
        const newLength = Math.round(buffer.length / ratio);
        const result = new Float32Array(newLength);
        let offsetResult = 0;
        let offsetBuffer = 0;
        while (offsetResult < result.length) {
            const nextOffsetBuffer = Math.round((offsetResult + 1) * ratio);
            let accum = 0;
            let count = 0;
            for (let i = offsetBuffer; i < nextOffsetBuffer && i < buffer.length; i++) {
                accum += buffer[i];
                count++;
            }
            result[offsetResult] = count > 0 ? accum / count : 0;
            offsetResult++;
            offsetBuffer = nextOffsetBuffer;
        }
        return result;
    }

    function floatTo16BitPCM(input) {
        const output = new Int16Array(input.length);
        for (let i = 0; i < input.length; i++) {
            const s = Math.max(-1, Math.min(1, input[i]));
            output[i] = s < 0 ? s * 0x8000 : s * 0x7FFF;
        }
        return output;
    }

    function arrayBufferToBase64(buffer) {
        const bytes = new Uint8Array(buffer);
        let binary = '';
        for (let i = 0; i < bytes.length; i++) {
            binary += String.fromCharCode(bytes[i]);
        }
        return btoa(binary);
    }

    function base64ToArrayBuffer(base64) {
        const binary = atob(base64);
        const len = binary.length;
        const bytes = new Uint8Array(len);
        for (let i = 0; i < len; i++) {
            bytes[i] = binary.charCodeAt(i);
        }
        return bytes.buffer;
    }

    // ==================== Audio Output (24kHz PCM) ====================
    function initPlaybackContext() {
        if (!playbackContext) {
            playbackContext = new (window.AudioContext || window.webkitAudioContext)({
                sampleRate: OUTPUT_SAMPLE_RATE
            });
        }
        if (playbackContext.state === 'suspended') {
            playbackContext.resume();
        }
    }

    function enqueueAudio(base64Data) {
        if (!playbackContext) initPlaybackContext();
        const arrayBuffer = base64ToArrayBuffer(base64Data);
        const int16Data = new Int16Array(arrayBuffer);
        const float32Data = new Float32Array(int16Data.length);
        for (let i = 0; i < int16Data.length; i++) {
            float32Data[i] = int16Data[i] / 32768;
        }
        audioQueue.push(float32Data);
        if (!isPlaying) {
            playNextChunk();
        }
    }

    function playNextChunk() {
        if (audioQueue.length === 0) {
            isPlaying = false;
            return;
        }
        isPlaying = true;
        const chunk = audioQueue.shift();
        const buffer = playbackContext.createBuffer(1, chunk.length, OUTPUT_SAMPLE_RATE);
        buffer.getChannelData(0).set(chunk);
        const source = playbackContext.createBufferSource();
        source.buffer = buffer;
        source.connect(playbackContext.destination);
        source.onended = function () {
            playNextChunk();
        };
        source.start();
    }

    // ==================== WebSocket Connection ====================
    function connectWebSocket(apiKey) {
        return new Promise((resolve, reject) => {
            const url = WS_URL + '?key=' + encodeURIComponent(apiKey);
            log('WS connecting...', 'ok');
            ws = new WebSocket(url);
            ws.binaryType = 'blob';

            ws.onopen = function () {
                log('WS onopen', 'ok');
                setDot('connecting');
                setStatus('Connecting...', 'active');
                sendSetupMessage();
            };

            ws.onmessage = async function (event) {
                let rawText;
                try {
                    if (event.data instanceof Blob) {
                        rawText = await event.data.text();
                    } else if (event.data instanceof ArrayBuffer) {
                        rawText = new TextDecoder().decode(event.data);
                    } else {
                        rawText = event.data;
                    }
                } catch (e) {
                    log('Blob read error: ' + e.message, 'error');
                    return;
                }
                handleServerMessage(rawText);
            };

            ws.onerror = function (error) {
                log('WS onerror: ' + (error.message || 'unknown'), 'error');
                setDot('error');
                setStatus('Connection error', 'error');
                reject(error);
            };

            ws.onclose = function (event) {
                log('WS onclose code=' + event.code + ' reason=' + event.reason, 'error');
                if (isRunning) {
                    setDot('error');
                    setStatus('Connection closed', 'error');
                    stopAssistant();
                }
            };

            setTimeout(() => {
                if (ws && ws.readyState === WebSocket.OPEN) {
                    resolve();
                }
            }, 5000);
        });
    }

    function sendSetupMessage() {
        const setupMessage = {
            setup: {
                model: MODEL,
                generationConfig: {
                    responseModalities: ['AUDIO'],
                    speechConfig: {
                        voiceConfig: {
                            prebuiltVoiceConfig: {
                                voiceName: VOICE_NAME
                            }
                        }
                    }
                },
                systemInstruction: {
                    parts: [{ text: SYSTEM_INSTRUCTION }]
                },
                tools: [{
                    functionDeclarations: [
                        {
                            name: 'open_app',
                            description: 'Opens an app on the device. Supported apps: youtube, whatsapp, chrome, camera.',
                            parameters: {
                                type: 'OBJECT',
                                properties: {
                                    app_name: {
                                        type: 'STRING',
                                        description: 'The name of the app to open: youtube, whatsapp, chrome, or camera'
                                    }
                                },
                                required: ['app_name']
                            }
                        },
                        {
                            name: 'toggle_flashlight',
                            description: 'Turns the camera flashlight on or off.',
                            parameters: {
                                type: 'OBJECT',
                                properties: {
                                    state: {
                                        type: 'BOOLEAN',
                                        description: 'true to turn on, false to turn off'
                                    }
                                },
                                required: ['state']
                            }
                        },
                        {
                            name: 'adjust_volume',
                            description: 'Adjusts the media volume up or down.',
                            parameters: {
                                type: 'OBJECT',
                                properties: {
                                    direction: {
                                        type: 'STRING',
                                        description: 'Direction to adjust volume: up or down'
                                    }
                                },
                                required: ['direction']
                            }
                        }
                    ]
                }]
            }
        };
        ws.send(JSON.stringify(setupMessage));
        log('Setup sent', 'ok');
    }

    function handleServerMessage(rawText) {
        let message;
        try {
            message = JSON.parse(rawText);
        } catch (e) {
            log('Parse error: ' + e.message, 'error');
            return;
        }

        if (message.error) {
            log('SERVER ERROR: ' + JSON.stringify(message.error), 'error');
            return;
        }

        if (message.setupComplete) {
            log('setupComplete received!', 'ok');
            isSetupComplete = true;
            setDot('connected');
            setStatus('Sun rahi hoon...', 'active');
            setOrbState('listening');
            return;
        }

        if (message.serverContent) {
            const content = message.serverContent;
            if (content.modelTurn && content.modelTurn.parts) {
                for (const part of content.modelTurn.parts) {
                    if (part.inlineData && part.inlineData.mimeType && part.inlineData.mimeType.startsWith('audio/')) {
                        setOrbState('speaking');
                        enqueueAudio(part.inlineData.data);
                    }
                }
            }
            if (content.turnComplete) {
                setOrbState('listening');
                setStatus('Sun rahi hoon...', 'active');
            }
            return;
        }

        if (message.toolCall) {
            log('toolCall: ' + JSON.stringify(message.toolCall), 'ok');
            handleToolCall(message.toolCall);
            return;
        }

        if (message.toolCallCancellation) {
            log('toolCallCancellation', 'error');
            return;
        }
    }

    function handleToolCall(toolCall) {
        const functionCalls = toolCall.functionCalls || [];
        const responses = [];

        for (const call of functionCalls) {
            const name = call.name;
            const args = call.args || {};
            let result;

            switch (name) {
                case 'open_app':
                    result = handleOpenApp(args.app_name);
                    break;
                case 'toggle_flashlight':
                    result = handleToggleFlashlight(args.state);
                    break;
                case 'adjust_volume':
                    result = handleAdjustVolume(args.direction);
                    break;
                default:
                    result = 'unknown_tool';
            }

            responses.push({
                id: call.id,
                name: name,
                response: { result: result }
            });
        }

        if (responses.length > 0 && ws && ws.readyState === WebSocket.OPEN) {
            const toolResponse = {
                toolResponse: {
                    functionResponses: responses
                }
            };
            ws.send(JSON.stringify(toolResponse));
            log('Tool response sent', 'ok');
        }
    }

    function handleOpenApp(appName) {
        if (window.AndroidBridge && window.AndroidBridge.open_app) {
            const result = window.AndroidBridge.open_app(appName);
            setStatus('App khol rahi hoon...', 'active');
            return result;
        }
        return 'bridge_unavailable';
    }

    function handleToggleFlashlight(state) {
        if (window.AndroidBridge && window.AndroidBridge.toggle_flashlight) {
            const result = window.AndroidBridge.toggle_flashlight(state);
            setStatus(state ? 'Flashlight on' : 'Flashlight off', 'active');
            return result;
        }
        return 'bridge_unavailable';
    }

    function handleAdjustVolume(direction) {
        if (window.AndroidBridge && window.AndroidBridge.adjust_volume) {
            const result = window.AndroidBridge.adjust_volume(direction);
            setStatus(direction === 'up' ? 'Volume up' : 'Volume down', 'active');
            return result;
        }
        return 'bridge_unavailable';
    }

    // ==================== Start / Stop ====================
    async function startAssistant() {
        const apiKey = apiKeyInput.value.trim();
        if (!apiKey) {
            setStatus('Pehle API key save karein', 'error');
            return;
        }

        toggleBtn.disabled = true;
        setStatus('Connecting...', 'active');
        setDot('connecting');
        debugLog.innerHTML = '';
        debugLog.classList.add('visible');
        log('Starting assistant...', 'ok');

        try {
            if (!playbackContext) {
                playbackContext = new (window.AudioContext || window.webkitAudioContext)({
                    sampleRate: OUTPUT_SAMPLE_RATE
                });
            }
            await playbackContext.resume();
            log('Playback AudioContext resumed', 'ok');

            await connectWebSocket(apiKey);
            await startAudioCapture();
            setButtonState(true);
            setStatus('Sun rahi hoon...', 'active');
            setOrbState('listening');
        } catch (err) {
            console.error('Start failed:', err);
            log('Start failed: ' + err.message, 'error');
            setStatus('Start fail ho gaya', 'error');
            setDot('error');
            stopAssistant();
        } finally {
            toggleBtn.disabled = false;
        }
    }

    function stopAssistant() {
        if (processorNode) {
            processorNode.disconnect();
            processorNode = null;
        }
        if (sourceNode) {
            sourceNode.disconnect();
            sourceNode = null;
        }
        if (mediaStream) {
            mediaStream.getTracks().forEach(track => track.stop());
            mediaStream = null;
        }
        if (audioContext) {
            audioContext.close();
            audioContext = null;
        }
        if (playbackContext) {
            playbackContext.close();
            playbackContext = null;
        }
        if (ws) {
            ws.close();
            ws = null;
        }
        audioQueue = [];
        isPlaying = false;
        isSetupComplete = false;
        micStarted = false;
        setButtonState(false);
        setOrbState('idle');
        setDot('');
        setStatus('Tap Start to begin', '');
    }

    // ==================== Event Listeners ====================
    saveKeyBtn.addEventListener('click', saveApiKey);

    toggleBtn.addEventListener('click', function () {
        if (isRunning) {
            stopAssistant();
        } else {
            startAssistant();
        }
    });

    // ==================== Init ====================
    loadApiKey();
    setOrbState('idle');
    setStatus('Tap Start to begin', '');

})();

package com.v7idea.geminilive.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live API (v1beta BidiGenerateContent) 原生 WebSocket 雙向串流用戶端：
 * - 支援 gemini-4-live 與 gemini-2.5-flash-native-audio
 * - 支援 16kHz PCM 麥克風即時串流、1 FPS 前置鏡頭 JPEG 串流、24kHz PCM 語音輸出
 * - 支援雙向即時逐字稿（inputTranscription / outputTranscription）
 * - 支援 Session Resumption（newHandle 擷取、斷線重連、GoAway 無縫換線與過期自動降級）
 * - 支援 NON_BLOCKING + SILENT 的 `save_memory` 長期記憶工具呼叫
 */
class GeminiLiveClient(
    private val listener: Listener
) {

    interface Listener {
        fun onSessionReady(resumedWithHandle: Boolean)
        fun onAudioChunkBase64(pcm24kBase64: String)
        fun onInputTranscriptDelta(text: String)
        fun onOutputTranscriptDelta(text: String)
        fun onInterrupted()
        fun onTurnComplete()
        fun onNewResumptionHandle(newHandle: String)
        fun onSaveMemoryFact(fact: String)
        fun onServerGoAway(timeLeft: String)
        fun onResumptionHandleRejected(reason: String)
        fun onDisconnected(errorMessage: String?)
    }

    companion object {
        private const val ENDPOINT_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket 長連線不設讀取逾時
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var activeResumptionHandle: String? = null
    private val isSetupCompleted = AtomicBoolean(false)
    private val isManuallyClosed = AtomicBoolean(false)

    /**
     * 建立 Gemini Live WebSocket 連線並送出初始 setup 封包
     */
    fun connect(
        apiKey: String,
        modelId: String,
        voiceName: String,
        systemInstruction: String,
        resumptionHandle: String?
    ) {
        disconnectInternal(notifyListener = false)
        activeResumptionHandle = resumptionHandle
        isSetupCompleted.set(false)
        isManuallyClosed.set(false)

        val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
        val url = "$ENDPOINT_BASE?key=$encodedKey"
        val request = Request.Builder().url(url).build()

        val targetSocket = okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (this@GeminiLiveClient.webSocket !== webSocket) return
                    val setupPayload = buildSetupJson(
                        modelId = modelId,
                        voiceName = voiceName,
                        systemInstruction = systemInstruction,
                        resumptionHandle = resumptionHandle
                    )
                    webSocket.send(setupPayload.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (this@GeminiLiveClient.webSocket !== webSocket) return
                    handleServerMessage(webSocket, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (this@GeminiLiveClient.webSocket !== webSocket) return
                    // Gemini BidiGenerateContent 常以 UTF-8 Binary Frame 傳送 JSON 訊息
                    handleServerMessage(webSocket, bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (this@GeminiLiveClient.webSocket !== webSocket) return
                    this@GeminiLiveClient.webSocket = null

                    if (isManuallyClosed.get()) return

                    // 若帶舊 newHandle 連線但尚未完成 setup 就被伺服器關閉（例如 Handle 過期或音色變更），自動觸發降級重連
                    if (!isSetupCompleted.get() && !resumptionHandle.isNullOrBlank()) {
                        listener.onResumptionHandleRejected(reason.ifBlank { "續傳代碼已失效 (code=$code)" })
                        return
                    }

                    val errMsg = if (code == 1000) null else "連線已中斷 ($code): ${reason.ifBlank { "請檢查 API Key 或網路狀態" }}"
                    listener.onDisconnected(errMsg)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (this@GeminiLiveClient.webSocket !== webSocket) return
                    this@GeminiLiveClient.webSocket = null

                    if (isManuallyClosed.get()) return

                    if (!isSetupCompleted.get() && !resumptionHandle.isNullOrBlank()) {
                        listener.onResumptionHandleRejected(t.localizedMessage ?: "續傳連線失敗")
                        return
                    }

                    listener.onDisconnected("連線失敗：${t.localizedMessage ?: "網路異常"}")
                }
            }
        )

        webSocket = targetSocket
    }

    /**
     * 傳送即時 16kHz PCM 麥克風音訊片段
     */
    fun sendAudioChunk(pcm16kBase64: String) {
        if (!isSetupCompleted.get()) return
        val socket = webSocket ?: return
        val payload = JSONObject().apply {
            put(
                "realtimeInput",
                JSONObject().apply {
                    put(
                        "audio",
                        JSONObject().apply {
                            put("mimeType", "audio/pcm;rate=16000")
                            put("data", pcm16kBase64)
                        }
                    )
                }
            )
        }
        socket.send(payload.toString())
    }

    /**
     * 傳送即時 1 FPS 前置鏡頭 JPEG 影像幀
     */
    fun sendVideoFrame(jpegBase64: String) {
        if (!isSetupCompleted.get()) return
        val socket = webSocket ?: return
        val payload = JSONObject().apply {
            put(
                "realtimeInput",
                JSONObject().apply {
                    put(
                        "video",
                        JSONObject().apply {
                            put("mimeType", "image/jpeg")
                            put("data", jpegBase64)
                        }
                    )
                }
            )
        }
        socket.send(payload.toString())
    }

    /**
     * 主動關閉對話連線
     */
    fun disconnect() {
        disconnectInternal(notifyListener = false)
    }

    private fun disconnectInternal(notifyListener: Boolean) {
        isManuallyClosed.set(true)
        isSetupCompleted.set(false)
        val oldSocket = webSocket
        webSocket = null
        runCatching {
            oldSocket?.close(1000, "Client closed")
        }
        if (notifyListener) {
            listener.onDisconnected(null)
        }
    }

    /**
     * 組裝 BidiGenerateContentSetup 初始握手封包
     */
    private fun buildSetupJson(
        modelId: String,
        voiceName: String,
        systemInstruction: String,
        resumptionHandle: String?
    ): JSONObject {
        val fullModelName = if (modelId.startsWith("models/")) modelId else "models/$modelId"

        val generationConfig = JSONObject().apply {
            put("responseModalities", JSONArray().put("AUDIO"))
            put(
                "speechConfig",
                JSONObject().apply {
                    put(
                        "voiceConfig",
                        JSONObject().apply {
                            put(
                                "prebuiltVoiceConfig",
                                JSONObject().apply {
                                    put("voiceName", voiceName)
                                }
                            )
                        }
                    )
                    put("languageCode", "cmn-TW")
                }
            )
            // gemini-4-live 預設指定 MINIMAL 以獲得 ~0.39s 超低首音延遲並完整支援工具 scheduling
            if (modelId.contains("gemini-4")) {
                put(
                    "thinkingConfig",
                    JSONObject().apply {
                        put("thinkingLevel", "MINIMAL")
                    }
                )
            }
        }

        val saveMemoryDecl = JSONObject().apply {
            put("name", "save_memory")
            put("description", "將使用者的重要個人資訊、名字、喜好、習慣或要求記住的事項存入永久記憶庫。")
            put("behavior", "NON_BLOCKING")
            put(
                "parameters",
                JSONObject().apply {
                    put("type", "OBJECT")
                    put(
                        "properties",
                        JSONObject().apply {
                            put(
                                "fact",
                                JSONObject().apply {
                                    put("type", "STRING")
                                    put("description", "要永久記住的一句話具體事實，例如：使用者名字叫 Louis")
                                }
                            )
                        }
                    )
                    put("required", JSONArray().put("fact"))
                }
            )
        }

        val sessionResumptionObj = JSONObject().apply {
            if (!resumptionHandle.isNullOrBlank()) {
                put("handle", resumptionHandle)
            }
        }

        val setupObj = JSONObject().apply {
            put("model", fullModelName)
            put("generationConfig", generationConfig)
            put(
                "systemInstruction",
                JSONObject().apply {
                    put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put("text", systemInstruction)
                        )
                    )
                }
            )
            // 開啟雙向語音逐字稿（顯示在對話視窗並寫入本地長期記憶）
            put("inputAudioTranscription", JSONObject())
            put("outputAudioTranscription", JSONObject())
            // 開啟滑動視窗壓縮，避免長時間對話累積過多歷史音訊 Token
            put(
                "contextWindowCompression",
                JSONObject().apply {
                    put("triggerTokens", 12000)
                    put(
                        "slidingWindow",
                        JSONObject().apply {
                            put("targetTokens", 6000)
                        }
                    )
                }
            )
            put("sessionResumption", sessionResumptionObj)
            put(
                "tools",
                JSONArray().put(
                    JSONObject().put(
                        "functionDeclarations",
                        JSONArray().put(saveMemoryDecl)
                    )
                )
            )
        }

        return JSONObject().put("setup", setupObj)
    }

    /**
     * 解析伺服器回傳的各類事件封包
     */
    private fun handleServerMessage(socket: WebSocket, rawJson: String) {
        try {
            val root = JSONObject(rawJson)

            // 1. Setup 握手完成
            if (root.has("setupComplete")) {
                if (isSetupCompleted.compareAndSet(false, true)) {
                    listener.onSessionReady(resumedWithHandle = !activeResumptionHandle.isNullOrBlank())
                }
                return
            }

            // 2. 擷取最新的 Session Resumption Handle (newHandle)
            root.optJSONObject("sessionResumptionUpdate")?.let { update ->
                val resumable = update.optBoolean("resumable", false)
                val newHandle = update.optString("newHandle", "")
                if (resumable && newHandle.isNotBlank()) {
                    listener.onNewResumptionHandle(newHandle)
                }
            }

            // 3. 伺服器連線即將重設通知 (GoAway，通常每 10 分鐘提前約 50~60 秒發出)
            root.optJSONObject("goAway")?.let { goAway ->
                val timeLeft = goAway.optString("timeLeft", "")
                listener.onServerGoAway(timeLeft)
            }

            // 4. 伺服器內容（音訊串流、雙向逐字稿、插話打斷、回合完成）
            root.optJSONObject("serverContent")?.let { content ->
                if (content.optBoolean("interrupted", false)) {
                    listener.onInterrupted()
                }

                // 使用者語音辨識逐字稿
                content.optJSONObject("inputTranscription")?.let { inTrans ->
                    val text = inTrans.optString("text", "")
                    if (text.isNotEmpty()) {
                        listener.onInputTranscriptDelta(text)
                    }
                }

                // Gemini 輸出語音逐字稿（顯示於畫面對話視窗）
                content.optJSONObject("outputTranscription")?.let { outTrans ->
                    val text = outTrans.optString("text", "")
                    if (text.isNotEmpty()) {
                        listener.onOutputTranscriptDelta(text)
                    }
                }

                // Gemini 輸出 24kHz PCM 音訊塊
                content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val inlineData = part.optJSONObject("inlineData")
                        if (inlineData != null) {
                            val mime = inlineData.optString("mimeType", "")
                            val data = inlineData.optString("data", "")
                            if (mime.startsWith("audio/") && data.isNotEmpty()) {
                                listener.onAudioChunkBase64(data)
                            }
                        }
                    }
                }

                if (content.optBoolean("turnComplete", false)) {
                    listener.onTurnComplete()
                }
            }

            // 5. 處理工具呼叫（例如自動寫入長期記憶 save_memory）
            root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                val responses = JSONArray()
                for (i in 0 until calls.length()) {
                    val fc = calls.optJSONObject(i) ?: continue
                    val callId = fc.optString("id", "")
                    val name = fc.optString("name", "")
                    val args = fc.optJSONObject("args") ?: JSONObject()

                    if (name == "save_memory") {
                        val fact = args.optString("fact", "").trim()
                        if (fact.isNotEmpty()) {
                            listener.onSaveMemoryFact(fact)
                        }
                        responses.put(
                            JSONObject().apply {
                                put("id", callId)
                                put("name", name)
                                put(
                                    "response",
                                    JSONObject().apply {
                                        put("result", JSONObject().put("saved", true))
                                        put("scheduling", "SILENT")
                                    }
                                )
                            }
                        )
                    }
                }

                if (responses.length() > 0) {
                    val replyPayload = JSONObject().put(
                        "toolResponse",
                        JSONObject().put("functionResponses", responses)
                    )
                    socket.send(replyPayload.toString())
                }
            }
        } catch (_: Exception) {
            // 忽略非預期單包解析異常
        }
    }
}

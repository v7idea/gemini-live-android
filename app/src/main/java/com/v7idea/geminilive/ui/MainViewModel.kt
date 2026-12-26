package com.v7idea.geminilive.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.v7idea.geminilive.data.MemoryStore
import com.v7idea.geminilive.media.LiveAudioEngine
import com.v7idea.geminilive.model.ChatMessage
import com.v7idea.geminilive.model.LiveConnectionState
import com.v7idea.geminilive.model.MessageRole
import com.v7idea.geminilive.network.GeminiLiveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val apiKey: String = "",
    val selectedVoice: String = "Puck",
    val selectedModel: String = "gemini-4-live",
    val connectionState: LiveConnectionState = LiveConnectionState.IDLE,
    val messages: List<ChatMessage> = emptyList(),
    val longTermFacts: List<String> = emptyList(),
    val hasValidHandle: Boolean = false,
    val statusText: String = "請輸入 API Key 並點擊「開始」進行對話",
    val errorText: String? = null,
    val showClearConfirmDialog: Boolean = false,
    val isSettingsExpanded: Boolean = true
) {
    /**
     * 只要已點擊「開始」（連線中、對話中或自動續傳重連中），主按鈕一律顯示「關閉」；
     * 按下「關閉」回到 IDLE 後，按鈕顯示「開始」。
     */
    val isSessionStarted: Boolean
        get() = connectionState != LiveConnectionState.IDLE
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val memoryStore = MemoryStore(application)
    private val audioEngine = LiveAudioEngine(application)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // 追蹤當前正在串流累加中的語音逐字稿氣泡 ID
    private var streamingUserMsgId: String? = null
    private var streamingModelMsgId: String? = null
    private val transcriptLock = Any()

    private lateinit var liveClient: GeminiLiveClient

    private val liveClientListener = object : GeminiLiveClient.Listener {
        override fun onSessionReady(resumedWithHandle: Boolean) {
                viewModelScope.launch(Dispatchers.Main) {
                    val resumeHint = if (resumedWithHandle) {
                        "已透過 newHandle 無縫接續先前的對話"
                    } else if (_uiState.value.messages.isNotEmpty() || _uiState.value.longTermFacts.isNotEmpty()) {
                        "已載入本地長期記憶與歷史紀錄，開始對話"
                    } else {
                        "已連上 Gemini Live，請直接說話！"
                    }

                    _uiState.update {
                        it.copy(
                            connectionState = LiveConnectionState.ACTIVE,
                            statusText = resumeHint,
                            errorText = null
                        )
                    }

                    // 啟動 16kHz 麥克風串流與 24kHz 喇叭輸出
                    audioEngine.start(
                        onMicPcmBase64 = { base64Chunk ->
                            liveClient.sendAudioChunk(base64Chunk)
                        },
                        onError = { audioErr ->
                            viewModelScope.launch(Dispatchers.Main) {
                                stopConversation(errorMessage = audioErr)
                            }
                        }
                    )
                }
            }

            override fun onAudioChunkBase64(pcm24kBase64: String) {
                audioEngine.enqueueOutputPcmBase64(pcm24kBase64)
            }

            override fun onInputTranscriptDelta(text: String) {
                appendStreamingTranscript(role = MessageRole.USER, delta = text)
            }

            override fun onOutputTranscriptDelta(text: String) {
                // 當 Gemini 開始回應時，先收尾使用者的逐字稿氣泡
                finalizeStreamingBubble(role = MessageRole.USER)
                appendStreamingTranscript(role = MessageRole.MODEL, delta = text)
            }

            override fun onInterrupted() {
                audioEngine.interruptPlayback()
                finalizeStreamingBubble(role = MessageRole.MODEL)
                persistCurrentStateToDisk()
            }

            override fun onTurnComplete() {
                finalizeStreamingBubble(role = MessageRole.USER)
                finalizeStreamingBubble(role = MessageRole.MODEL)
                persistCurrentStateToDisk()
            }

            override fun onNewResumptionHandle(newHandle: String) {
                memoryStore.saveResumptionHandle(newHandle)
                _uiState.update { it.copy(hasValidHandle = true) }
            }

            override fun onSaveMemoryFact(fact: String) {
                viewModelScope.launch(Dispatchers.IO) {
                    val currentMsgs = _uiState.value.messages
                    val updatedFacts = memoryStore.addLongTermFact(fact, currentMsgs)
                    _uiState.update {
                        it.copy(
                            longTermFacts = updatedFacts,
                            statusText = "已自動記住：$fact"
                        )
                    }
                }
            }

            override fun onServerGoAway(timeLeft: String) {
                // WebSocket 約每 10 分鐘自動輪替，利用最新 newHandle 無感重連
                viewModelScope.launch(Dispatchers.Main) {
                    if (_uiState.value.connectionState == LiveConnectionState.IDLE) return@launch
                    audioEngine.stop()
                    _uiState.update {
                        it.copy(
                            connectionState = LiveConnectionState.RECONNECTING,
                            statusText = "連線週期輪替，正在透過 newHandle 自動續傳..."
                        )
                    }
                    connectInternal(forceWithoutHandle = false)
                }
            }

            override fun onResumptionHandleRejected(reason: String) {
                // 若舊的 newHandle 在伺服器端已失效（或使用者切換了音色／模型），自動清除舊 Handle 並改以長期記憶重連
                viewModelScope.launch(Dispatchers.Main) {
                    memoryStore.invalidateResumptionHandle()
                    _uiState.update {
                        it.copy(
                            hasValidHandle = false,
                            connectionState = LiveConnectionState.RECONNECTING,
                            statusText = "舊續傳代碼已過期，自動改以本地長期記憶接續對話..."
                        )
                    }
                    connectInternal(forceWithoutHandle = true)
                }
            }

            override fun onDisconnected(errorMessage: String?) {
                viewModelScope.launch(Dispatchers.Main) {
                    stopConversation(errorMessage = errorMessage)
                }
            }
    }

    init {
        liveClient = GeminiLiveClient(liveClientListener)
        loadPersistedState()
    }

    private fun loadPersistedState() {
        val savedKey = memoryStore.getApiKey()
        val savedVoice = memoryStore.getVoiceName()
        val savedModel = memoryStore.getModelId()
        val validHandle = memoryStore.getValidResumptionHandle()
        val persisted = memoryStore.loadMemoryData()

        val initialStatus = when {
            savedKey.isBlank() -> "請先輸入 Gemini API Key，再按下「開始」"
            validHandle != null -> "偵測到有效續傳代碼（newHandle），按下「開始」即可接續對話"
            persisted.messages.isNotEmpty() || persisted.facts.isNotEmpty() ->
                "已載入先前對話紀錄與長期記憶，按下「開始」即可接續對話"
            else -> "準備就緒，按下「開始」開啟即時語音與鏡頭對話"
        }

        _uiState.update {
            it.copy(
                apiKey = savedKey,
                selectedVoice = savedVoice,
                selectedModel = savedModel,
                messages = persisted.messages,
                longTermFacts = persisted.facts,
                hasValidHandle = validHandle != null,
                statusText = initialStatus,
                isSettingsExpanded = savedKey.isBlank()
            )
        }
    }

    fun updateApiKey(newKey: String) {
        memoryStore.saveApiKey(newKey)
        _uiState.update { it.copy(apiKey = newKey, errorText = null) }
    }

    fun updateVoice(voiceName: String) {
        if (_uiState.value.selectedVoice == voiceName) return
        memoryStore.saveVoiceName(voiceName)
        // 切換音色時，舊 Session Handle 綁定原音色無法共用，改由長期記憶接續新音色
        memoryStore.invalidateResumptionHandle()
        _uiState.update {
            it.copy(
                selectedVoice = voiceName,
                hasValidHandle = false
            )
        }
    }

    fun updateModel(modelId: String) {
        if (_uiState.value.selectedModel == modelId) return
        memoryStore.saveModelId(modelId)
        memoryStore.invalidateResumptionHandle()
        _uiState.update {
            it.copy(
                selectedModel = modelId,
                hasValidHandle = false
            )
        }
    }

    fun toggleSettingsExpanded() {
        _uiState.update { it.copy(isSettingsExpanded = !it.isSettingsExpanded) }
    }

    /**
     * 點擊「開始」開啟 Gemini Live 即時對話
     */
    fun startConversation() {
        val state = _uiState.value
        if (state.isSessionStarted) return

        val trimmedKey = state.apiKey.trim()
        if (trimmedKey.isEmpty()) {
            _uiState.update {
                it.copy(
                    errorText = "請先輸入有效的 Gemini API Key",
                    isSettingsExpanded = true
                )
            }
            return
        }

        memoryStore.saveApiKey(trimmedKey)
        _uiState.update {
            it.copy(
                connectionState = LiveConnectionState.CONNECTING,
                statusText = "正在連線至 Gemini Live...",
                errorText = null,
                isSettingsExpanded = false
            )
        }

        connectInternal(forceWithoutHandle = false)
    }

    private fun connectInternal(forceWithoutHandle: Boolean) {
        val state = _uiState.value
        val handle = if (forceWithoutHandle) null else memoryStore.getValidResumptionHandle()
        val systemInstruction = memoryStore.buildSystemInstruction(
            facts = state.longTermFacts,
            historyMessages = state.messages,
            isResumingWithHandle = handle != null
        )

        _uiState.update { it.copy(hasValidHandle = handle != null) }

        liveClient.connect(
            apiKey = state.apiKey.trim(),
            modelId = state.selectedModel,
            voiceName = state.selectedVoice,
            systemInstruction = systemInstruction,
            resumptionHandle = handle
        )
    }

    /**
     * 點擊「關閉」（或連線中斷）停止對話，按鈕恢復為「開始」，並立即將對話落盤保存
     */
    fun stopConversation(errorMessage: String? = null, saveState: Boolean = true) {
        audioEngine.stop()
        liveClient.disconnect()

        finalizeStreamingBubble(role = MessageRole.USER)
        finalizeStreamingBubble(role = MessageRole.MODEL)

        if (saveState) {
            persistCurrentStateSync()
        }

        val hasHandleNow = memoryStore.getValidResumptionHandle() != null
        _uiState.update {
            it.copy(
                connectionState = LiveConnectionState.IDLE,
                hasValidHandle = hasHandleNow,
                statusText = if (errorMessage != null) {
                    "對話已停止"
                } else if (hasHandleNow || it.messages.isNotEmpty()) {
                    "對話已關閉（下次按「開始」可接續對話）"
                } else {
                    "對話已關閉，按下「開始」可重新開啟"
                },
                errorText = errorMessage
            )
        }
    }

    /**
     * 前置鏡頭每秒回傳 1 張 JPEG Base64 畫面
     */
    fun onCameraFrameCaptured(jpegBase64: String) {
        if (_uiState.value.connectionState == LiveConnectionState.ACTIVE) {
            liveClient.sendVideoFrame(jpegBase64)
        }
    }

    // -------------------- 清除紀錄與二次確認彈窗 --------------------

    fun requestClearHistory() {
        _uiState.update { it.copy(showClearConfirmDialog = true) }
    }

    fun dismissClearDialog() {
        _uiState.update { it.copy(showClearConfirmDialog = false) }
    }

    /**
     * 使用者於彈窗確認清除後執行：清空對話文字、newHandle 與長期記憶
     */
    fun confirmClearHistory() {
        if (_uiState.value.isSessionStarted) {
            stopConversation(saveState = false)
        }
        synchronized(transcriptLock) {
            streamingUserMsgId = null
            streamingModelMsgId = null
        }
        memoryStore.clearAllConversationAndMemory()
        _uiState.update {
            it.copy(
                messages = emptyList(),
                longTermFacts = emptyList(),
                hasValidHandle = false,
                showClearConfirmDialog = false,
                statusText = "已清除所有對話紀錄與長期記憶",
                errorText = null
            )
        }
    }

    // -------------------- 生命週期保存（防止滑掉 App 遺失最新一句話） --------------------

    fun onAppBackgrounded() {
        persistCurrentStateSync()
    }

    override fun onCleared() {
        persistCurrentStateSync()
        audioEngine.stop()
        liveClient.disconnect()
        super.onCleared()
    }

    // -------------------- 逐字稿串流氣泡更新與持久化 --------------------

    private fun appendStreamingTranscript(role: MessageRole, delta: String) {
        if (delta.isEmpty()) return
        synchronized(transcriptLock) {
            val activeId = if (role == MessageRole.USER) streamingUserMsgId else streamingModelMsgId
            val currentList = _uiState.value.messages.toMutableList()

            if (activeId != null) {
                val index = currentList.indexOfFirst { it.id == activeId }
                if (index >= 0) {
                    val old = currentList[index]
                    currentList[index] = old.copy(
                        text = old.text + delta,
                        isStreaming = true
                    )
                    _uiState.update { it.copy(messages = currentList) }
                    return
                }
            }

            val newMsg = ChatMessage(
                role = role,
                text = delta,
                isStreaming = true
            )
            if (role == MessageRole.USER) {
                streamingUserMsgId = newMsg.id
            } else {
                streamingModelMsgId = newMsg.id
            }
            currentList.add(newMsg)
            _uiState.update { it.copy(messages = currentList) }
        }
    }

    private fun finalizeStreamingBubble(role: MessageRole) {
        synchronized(transcriptLock) {
            val activeId = if (role == MessageRole.USER) streamingUserMsgId else streamingModelMsgId
                ?: return

            val currentList = _uiState.value.messages.map { msg ->
                if (msg.id == activeId) {
                    msg.copy(text = msg.text.trim(), isStreaming = false)
                } else {
                    msg
                }
            }.filter { it.text.isNotBlank() }

            if (role == MessageRole.USER) {
                streamingUserMsgId = null
            } else {
                streamingModelMsgId = null
            }
            _uiState.update { it.copy(messages = currentList) }
        }
    }

    private fun persistCurrentStateToDisk() {
        val snapshot = _uiState.value
        viewModelScope.launch(Dispatchers.IO) {
            memoryStore.saveMemoryData(
                facts = snapshot.longTermFacts,
                messages = snapshot.messages
            )
        }
    }

    private fun persistCurrentStateSync() {
        val snapshot = _uiState.value
        memoryStore.saveMemoryData(
            facts = snapshot.longTermFacts,
            messages = snapshot.messages
        )
    }
}

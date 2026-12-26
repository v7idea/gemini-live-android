package com.v7idea.geminilive.model

import java.util.UUID

/**
 * 訊息角色類型
 */
enum class MessageRole {
    USER,
    MODEL,
    SYSTEM
}

/**
 * 畫面顯示與本地持久化儲存的對話訊息結構
 */
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val isStreaming: Boolean = false
)

/**
 * Gemini Live 連線狀態
 */
enum class LiveConnectionState {
    IDLE,           // 未開啟（按鈕顯示「開始」）
    CONNECTING,     // 建立連線與傳送 setup 中
    ACTIVE,         // 即時語音＋前置鏡頭對話進行中（按鈕顯示「關閉」）
    RECONNECTING    // GoAway 或斷線自動帶入 newHandle 重連中
}

/**
 * 預設音色選項
 */
data class VoiceOption(
    val voiceName: String,
    val displayName: String
)

val DEFAULT_VOICES = listOf(
    VoiceOption("Puck", "Puck（活潑開朗）"),
    VoiceOption("Aoede", "Aoede（自然溫和）"),
    VoiceOption("Kore", "Kore（清晰穩重）"),
    VoiceOption("Zephyr", "Zephyr（清亮輕快）"),
    VoiceOption("Charon", "Charon（低沉磁性）")
)

/**
 * 支援的 Live 模型選項（預設使用 gemini-4-live）
 */
data class ModelOption(
    val modelId: String,
    val displayName: String
)

val DEFAULT_MODELS = listOf(
    ModelOption("gemini-4-live", "gemini-4-live（預設推薦）"),
    ModelOption("gemini-2.5-flash-native-audio-preview-12-2025", "gemini-2.5-flash-native-audio（相容備援）")
)

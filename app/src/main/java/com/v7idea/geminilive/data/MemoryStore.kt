package com.v7idea.geminilive.data

import android.content.Context
import com.v7idea.geminilive.model.ChatMessage
import com.v7idea.geminilive.model.DEFAULT_MODELS
import com.v7idea.geminilive.model.DEFAULT_VOICES
import com.v7idea.geminilive.model.MessageRole
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 本地持久化儲存管理：
 * 1. 儲存使用者輸入的 API Key、音色與模型設定。
 * 2. 儲存 Gemini Live 的短期續傳代碼（newHandle）與更新時間（90 分鐘內有效，供滑掉重開無縫接續）。
 * 3. 儲存長期記憶事實（Long-Term Facts）與完整對話文字紀錄（即使超過 2 小時或隔天重開也能接續上下文）。
 */
class MemoryStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "gemini_live_prefs"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_RESUMPTION_HANDLE = "resumption_handle"
        private const val KEY_HANDLE_UPDATED_AT = "handle_updated_at"

        private const val MEMORY_FILE_NAME = "gemini_live_memory.json"

        // Google 官方保留 Resumption Handle 約 2 小時，保守抓 90 分鐘內有效
        private const val HANDLE_TTL_MS = 90L * 60L * 1000L
        private const val MAX_STORED_FACTS = 60
        private const val MAX_STORED_MESSAGES = 200
        private const val RECENT_TRANSCRIPT_PROMPT_COUNT = 30
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val memoryFile = File(appContext.filesDir, MEMORY_FILE_NAME)
    private val fileLock = Any()

    // -------------------- API Key 與偏好設定 --------------------

    fun getApiKey(): String = prefs.getString(KEY_API_KEY, "") ?: ""

    fun saveApiKey(apiKey: String) {
        prefs.edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun getVoiceName(): String =
        prefs.getString(KEY_VOICE_NAME, DEFAULT_VOICES.first().voiceName)
            ?: DEFAULT_VOICES.first().voiceName

    fun saveVoiceName(voiceName: String) {
        prefs.edit().putString(KEY_VOICE_NAME, voiceName).apply()
    }

    fun getModelId(): String =
        prefs.getString(KEY_MODEL_ID, DEFAULT_MODELS.first().modelId)
            ?: DEFAULT_MODELS.first().modelId

    fun saveModelId(modelId: String) {
        prefs.edit().putString(KEY_MODEL_ID, modelId).apply()
    }

    // -------------------- Session Resumption (newHandle) --------------------

    /**
     * 立即同步寫入最新的 newHandle（使用 commit 確保即使使用者下一秒滑掉 App 也不會遺失）
     */
    fun saveResumptionHandle(newHandle: String) {
        if (newHandle.isBlank()) return
        prefs.edit()
            .putString(KEY_RESUMPTION_HANDLE, newHandle)
            .putLong(KEY_HANDLE_UPDATED_AT, System.currentTimeMillis())
            .commit()
    }

    /**
     * 取得尚未過期的 newHandle；若已超過 90 分鐘則自動清除並回傳 null（改由長期記憶接手）
     */
    fun getValidResumptionHandle(): String? {
        val handle = prefs.getString(KEY_RESUMPTION_HANDLE, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val updatedAt = prefs.getLong(KEY_HANDLE_UPDATED_AT, 0L)
        val elapsed = System.currentTimeMillis() - updatedAt
        return if (updatedAt > 0L && elapsed <= HANDLE_TTL_MS) {
            handle
        } else {
            invalidateResumptionHandle()
            null
        }
    }

    /**
     * 當伺服器通知 Handle 失效或使用者手動清除時呼叫
     */
    fun invalidateResumptionHandle() {
        prefs.edit()
            .remove(KEY_RESUMPTION_HANDLE)
            .remove(KEY_HANDLE_UPDATED_AT)
            .commit()
    }

    // -------------------- 長期記憶事實與歷史對話紀錄 --------------------

    data class PersistedMemoryData(
        val facts: List<String>,
        val messages: List<ChatMessage>
    )

    fun loadMemoryData(): PersistedMemoryData = synchronized(fileLock) {
        if (!memoryFile.exists()) {
            return PersistedMemoryData(emptyList(), emptyList())
        }
        return try {
            val root = JSONObject(memoryFile.readText(Charsets.UTF_8))
            val factsJson = root.optJSONArray("facts") ?: JSONArray()
            val facts = mutableListOf<String>()
            for (i in 0 until factsJson.length()) {
                val item = factsJson.optString(i).trim()
                if (item.isNotEmpty()) facts.add(item)
            }

            val messagesJson = root.optJSONArray("messages") ?: JSONArray()
            val messages = mutableListOf<ChatMessage>()
            for (i in 0 until messagesJson.length()) {
                val obj = messagesJson.optJSONObject(i) ?: continue
                val roleStr = obj.optString("role", MessageRole.MODEL.name)
                val role = runCatching { MessageRole.valueOf(roleStr) }
                    .getOrDefault(MessageRole.MODEL)
                val text = obj.optString("text", "")
                if (text.isNotBlank()) {
                    messages.add(
                        ChatMessage(
                            id = obj.optString("id", "${i}_${System.currentTimeMillis()}"),
                            role = role,
                            text = text,
                            timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                            isStreaming = false
                        )
                    )
                }
            }
            PersistedMemoryData(facts = facts, messages = messages)
        } catch (_: Exception) {
            PersistedMemoryData(emptyList(), emptyList())
        }
    }

    fun saveMemoryData(facts: List<String>, messages: List<ChatMessage>) = synchronized(fileLock) {
        try {
            val trimmedFacts = facts
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .takeLast(MAX_STORED_FACTS)

            val trimmedMessages = messages
                .filter { it.role != MessageRole.SYSTEM && it.text.isNotBlank() }
                .takeLast(MAX_STORED_MESSAGES)

            val factsArray = JSONArray()
            trimmedFacts.forEach { factsArray.put(it) }

            val messagesArray = JSONArray()
            trimmedMessages.forEach { msg ->
                messagesArray.put(
                    JSONObject().apply {
                        put("id", msg.id)
                        put("role", msg.role.name)
                        put("text", msg.text)
                        put("timestamp", msg.timestamp)
                    }
                )
            }

            val root = JSONObject().apply {
                put("facts", factsArray)
                put("messages", messagesArray)
            }

            // 使用暫存檔原子寫入，避免滑掉 App 瞬間造成檔案損毀
            val tmpFile = File(appContext.filesDir, "$MEMORY_FILE_NAME.tmp")
            tmpFile.writeText(root.toString(), Charsets.UTF_8)
            if (!tmpFile.renameTo(memoryFile)) {
                memoryFile.writeText(root.toString(), Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (_: Exception) {
            // 忽略單次寫入例外，確保 UI 不崩潰
        }
    }

    /**
     * 新增一筆長期記憶事實並立即落盤，回傳更新後的事實清單
     */
    fun addLongTermFact(newFact: String, currentMessages: List<ChatMessage>): List<String> =
        synchronized(fileLock) {
            val clean = newFact.trim()
            val current = loadMemoryData().facts.toMutableList()
            if (clean.isNotEmpty() && !current.contains(clean)) {
                current.add(clean)
            }
            val updated = current.takeLast(MAX_STORED_FACTS)
            saveMemoryData(updated, currentMessages)
            updated
        }

    /**
     * 清除所有歷史對話紀錄、長期記憶與 newHandle（保留 API Key 與音色設定方便使用者繼續測試）
     */
    fun clearAllConversationAndMemory() = synchronized(fileLock) {
        invalidateResumptionHandle()
        if (memoryFile.exists()) {
            memoryFile.delete()
        }
        val tmpFile = File(appContext.filesDir, "$MEMORY_FILE_NAME.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }
    }

    /**
     * 組裝給 Gemini Live 的 System Instruction：
     * 結合「台灣繁體中文語音視覺助手人設」＋「長期記憶事實」＋「近期歷史對話紀錄」，
     * 讓使用者無論是滑掉重開或隔天再打開，AI 都能無縫接續先前的話題。
     */
    fun buildSystemInstruction(
        facts: List<String>,
        historyMessages: List<ChatMessage>,
        isResumingWithHandle: Boolean
    ): String {
        val sb = StringBuilder()
        sb.appendLine("你是一位親切、聰明且反應自然的語音與視覺 AI 夥伴，請一律使用「繁體中文（台灣日常口語）」簡潔自然地與使用者對話。")
        sb.appendLine("你可以聽見使用者的聲音，也能透過手機前置鏡頭即時看見使用者與眼前的畫面（當使用者問你看到什麼時，請直接根據鏡頭畫面回答）。")
        sb.appendLine("【長期記憶規則】當使用者在對話中提到自己的名字、身分、喜好、習慣、重要計畫或希望你記住的資訊時，請主動呼叫 `save_memory` 工具將該重點記錄下來，無須刻意口頭報告「我已呼叫工具」。")

        if (facts.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("【你已經記住的使用者長期記憶】")
            facts.forEach { fact ->
                sb.appendLine("- $fact")
            }
        }

        // 若沒有帶入短期 newHandle（例如超過 90 分鐘重開，或新建立 Session），自動附上近期文字對話紀錄以無縫接續
        val recentTurns = historyMessages
            .filter { (it.role == MessageRole.USER || it.role == MessageRole.MODEL) && it.text.isNotBlank() }
            .takeLast(RECENT_TRANSCRIPT_PROMPT_COUNT)

        if (!isResumingWithHandle && recentTurns.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("【你們先前的對話紀錄（使用者剛重新開啟 App，請自然接續先前的脈絡，不要假裝第一次見面）】")
            recentTurns.forEach { msg ->
                val speaker = if (msg.role == MessageRole.USER) "使用者" else "你（AI）"
                sb.appendLine("$speaker：${msg.text}")
            }
        }

        return sb.toString().trim()
    }
}

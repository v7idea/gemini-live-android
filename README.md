# Gemini Live 即時語音視覺助手 (Android)

這是一個串接 **Gemini Live API (`BidiGenerateContent` WebSocket)** 的原生 Android 實驗專案，支援 **雙向即時語音（含插話打斷與硬體回音消除）**、**前置鏡頭即時視覺（1 FPS）**、**短期續傳代碼（`newHandle`）** 以及 **本地長期記憶（Long-Term Persistent Memory）**。

## 功能一覽

1. **自備 API Key 與聲音挑選**：
   - 於畫面上方輸入 Google AI Studio 申請的 Gemini API Key（自動保存在手機本機，支援眼睛圖示顯示／隱藏）。
   - 可自由挑選喜歡的預設音色（`Puck`、`Aoede`、`Kore`、`Zephyr`、`Charon`）與切換模型（預設為 `gemini-4-live`，另附 `gemini-2.5-flash-native-audio-preview-12-2025` 備援）。
2. **麥克風 ＋ 前置鏡頭即時串流**：
   - **麥克風輸入**：`16kHz / 16-bit / Mono PCM` 即時串流，啟用 Android `VOICE_COMMUNICATION` 與硬體 `AcousticEchoCanceler`（AEC），外放喇叭對話也不易自我回音打斷。
   - **語音輸出**：`24kHz / 16-bit / Mono PCM` 低延遲播放佇列，支援使用者隨時插話（收到 `interrupted` 立即清空播放緩衝區）。
   - **前置鏡頭（Front Camera）**：畫面左上顯示即時預覽，對話進行期間每秒自動擷取 1 張壓縮後的 JPEG（`1 FPS`）傳送給 Gemini Live，可直接問它「你看到我手上拿什麼？」。
3. **「開始 ↔ 關閉」單鍵切換**：
   - 待機時顯示 **「開始」**；按下開啟對話後，按鈕立即切換顯示 **「關閉」**；按下 **「關閉」** 即斷開對話並變回 **「開始」**。
4. **雙層持續記憶（滑掉 App 或隔天重開皆可接續）**：
   - **短期無縫續傳（`newHandle`）**：自動監聽 `sessionResumptionUpdate`，每當 `resumable == true` 即同步寫入本機。90 分鐘內滑掉或重開 App 按下「開始」，直接帶入 `newHandle` 恢復原連線上下文；亦支援每 10 分鐘 `goAway` 自動換線續傳。
   - **跨天長期記憶（本地持久化）**：內建 `NON_BLOCKING + SILENT` 的 `save_memory` 工具讓 AI 自動記住使用者重要資訊，並即時將雙向對話逐字稿寫入本機 `gemini_live_memory.json`。即使超過 2 小時 `newHandle` 過期，重開時也會自動注入長期記憶與近期對話脈絡，且畫面完整保留歷史對話文字。
5. **清除紀錄與二次確認保護**：
   - 點擊右下角 **「清除」** 按鈕時，會先彈出確認視窗詢問是否確定清除；確認後才會清空所有歷史對話、`newHandle` 與長期記憶。

## 專案目錄結構

- `app/src/main/java/com/v7idea/geminilive/`
  - `MainActivity.kt`：主入口與生命週期落盤保護、對話期間螢幕常亮控制。
  - `model/ChatModels.kt`：對話訊息、連線狀態、音色與模型定義。
  - `data/MemoryStore.kt`：API Key、`newHandle`（含 90 分鐘效期檢查）、長期記憶與歷史對話原子化落盤管理。
  - `media/LiveAudioEngine.kt`：16kHz 錄音、24kHz 播放佇列、硬體 AEC 回音消除與外放喇叭路由。
  - `media/FrontCameraStreamer.kt`：CameraX 前置鏡頭預覽與 1 FPS JPEG 縮圖擷取。
  - `network/GeminiLiveClient.kt`：OkHttp WebSocket `v1beta BidiGenerateContent` 雙向協定、`save_memory` 工具回呼與 `newHandle` 自動降級重連。
  - `ui/MainViewModel.kt` & `ui/MainScreen.kt`：Jetpack Compose 狀態管理與使用者介面。

## 如何開啟與安裝到 Android 手機

1. 開啟 **Android Studio**（建議 Ladybug 2024.2.1 或更新版本，內建 JDK 17/21）。
2. 點擊 **Open**，選擇此目錄：`gemini-live-android`。
3. 等待 Android Studio 自動下載 Gradle 8.11.1 並完成 **Gradle Sync**。
4. 以 USB 或 Wi-Fi 連接 Android 實機（Android 8.0 / API 26 以上，建議使用實機測試麥克風與前置鏡頭）。
5. 點擊上方執行按鈕（**Run 'app'**）安裝並啟動 App。

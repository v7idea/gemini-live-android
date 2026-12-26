package com.v7idea.geminilive.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 雙向即時音訊引擎（針對 Android 硬體 VoIP 通道穩定化設計）：
 * - 輸入（麥克風）：16,000 Hz, 16-bit PCM, Mono，使用系統 VOICE_COMMUNICATION 啟用硬體級回音消除（AEC），
 *   不重複掛載軟體 AcousticEchoCanceler 以免觸發雙重動態壓制（Ducking）。
 * - 輸出（喇叭）：24,000 Hz, 16-bit PCM, Mono，配置 500ms 抗網路抖動緩衝區，並在對話空檔自動補入
 *   20ms 低水位靜音保活訊框（Silence Keep-Alive），防止 AudioFlinger BUFFER TIMEOUT 進入 out_standby
 *   造成每句開頭音量暴衝再驟降（vol index 跳變）。
 */
class LiveAudioEngine(context: Context) {

    companion object {
        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000

        // 每 80ms 送出一包 16kHz 16-bit Mono 音訊 (16000 * 2 bytes * 0.08s = 2560 bytes)
        private const val INPUT_CHUNK_BYTES = 2560

        // 播放切片大小：每 40ms 寫入一次 (24000 * 2 bytes * 0.04s = 1920 bytes)，確保插話打斷反應 < 40ms
        private const val OUTPUT_SLICE_BYTES = 1920

        // 500ms 硬體緩衝區 (24000 * 2 bytes * 0.5s = 24000 bytes)，吸收 Wi-Fi 封包抖動避免 underrun
        private const val MIN_PLAYBACK_BUFFER_BYTES = 24000

        // 20ms 零值靜音保活訊框 (480 frames = 960 bytes)，防止 VoIP 通道閒置 2.5s 進入 out_standby 重設增益
        private const val SILENCE_KEEPALIVE_FRAMES = 480
        private const val SILENCE_LOW_WATERMARK_FRAMES = 960L // 低於 40ms 時補一幀 20ms 靜音
    }

    private data class QueuedAudio(val generation: Long, val pcmBytes: ByteArray)

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isRunning = AtomicBoolean(false)
    private val playbackGeneration = AtomicLong(0L)
    private val silenceFrame20ms = ByteArray(SILENCE_KEEPALIVE_FRAMES * 2)

    private var recordJob: Job? = null
    private var playJob: Job? = null
    private var playChannel: Channel<QueuedAudio>? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var totalFramesWritten: Long = 0L
    private val trackLock = Any()

    /**
     * 啟動雙向收音與播音引擎
     */
    @SuppressLint("MissingPermission")
    fun start(onMicPcmBase64: (String) -> Unit, onError: (String) -> Unit) {
        if (!isRunning.compareAndSet(false, true)) return

        try {
            configureCommunicationAudioRouting(enable = true)

            // 共用同一個 Audio Session ID，讓系統底層回音參考路徑對齊
            val sharedSessionId = audioManager.generateAudioSessionId()

            // 1. 建立 24kHz AudioTrack 播放引擎（500ms 抗抖動緩衝）
            val minPlayBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(MIN_PLAYBACK_BUFFER_BYTES)

            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minPlayBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (sharedSessionId != AudioManager.ERROR) {
                trackBuilder.setSessionId(sharedSessionId)
            }

            val track = trackBuilder.build()
            track.play()
            synchronized(trackLock) {
                audioTrack = track
                totalFramesWritten = 0L
            }

            // 2. 建立 16kHz AudioRecord 收音引擎（交由系統 VOICE_COMMUNICATION 原生硬體 AEC 處理）
            val minRecBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(INPUT_CHUNK_BYTES * 4)

            val recordBuilder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(INPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minRecBuf)

            val recorder = recordBuilder.build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                stop()
                onError("麥克風初始化失敗，請確認錄音權限或是否被其他應用程式佔用。")
                return
            }

            audioRecord = recorder
            recorder.startRecording()

            // 3. 啟動播放佇列與靜音保活背景協程
            val channel = Channel<QueuedAudio>(Channel.UNLIMITED)
            playChannel = channel
            playJob = engineScope.launch {
                while (isRunning.get() && isActive) {
                    val received = channel.tryReceive().getOrNull()
                    if (received != null) {
                        if (received.generation != playbackGeneration.get()) continue

                        var offset = 0
                        while (offset < received.pcmBytes.size && isRunning.get() && isActive) {
                            if (received.generation != playbackGeneration.get()) break
                            val len = minOf(OUTPUT_SLICE_BYTES, received.pcmBytes.size - offset)
                            synchronized(trackLock) {
                                val activeTrack = audioTrack
                                if (activeTrack != null && activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    val written = activeTrack.write(received.pcmBytes, offset, len)
                                    if (written > 0) {
                                        totalFramesWritten += (written / 2).toLong()
                                    }
                                }
                            }
                            offset += len
                        }
                    } else {
                        // 佇列無語音時：檢查硬體緩衝剩餘幀數，低於 40ms 水位時補入 20ms 靜音防止通道休眠跳音量
                        var needSleepMs = 15L
                        synchronized(trackLock) {
                            val activeTrack = audioTrack
                            if (activeTrack != null && activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                val headPos = activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                val pendingFrames = (totalFramesWritten - headPos).coerceAtLeast(0L)
                                if (pendingFrames < SILENCE_LOW_WATERMARK_FRAMES) {
                                    val written = activeTrack.write(
                                        silenceFrame20ms,
                                        0,
                                        silenceFrame20ms.size,
                                        AudioTrack.WRITE_NON_BLOCKING
                                    )
                                    if (written > 0) {
                                        totalFramesWritten += (written / 2).toLong()
                                    }
                                } else {
                                    needSleepMs = 20L
                                }
                            }
                        }
                        delay(needSleepMs)
                    }
                }
            }

            // 4. 啟動麥克風連續串流協程
            recordJob = engineScope.launch {
                val buffer = ByteArray(INPUT_CHUNK_BYTES)
                while (isRunning.get() && isActive) {
                    val readBytes = recorder.read(buffer, 0, buffer.size)
                    if (readBytes > 0 && isRunning.get()) {
                        val actualBytes = if (readBytes == buffer.size) {
                            buffer
                        } else {
                            buffer.copyOf(readBytes)
                        }
                        val base64 = Base64.encodeToString(actualBytes, Base64.NO_WRAP)
                        onMicPcmBase64(base64)
                    }
                }
            }
        } catch (e: Exception) {
            stop()
            onError("啟動音訊引擎發生錯誤：${e.localizedMessage ?: "未知錯誤"}")
        }
    }

    /**
     * 將 Gemini Live 回傳的 Base64 24kHz PCM 音訊推入播放佇列
     */
    fun enqueueOutputPcmBase64(base64Data: String) {
        if (!isRunning.get() || base64Data.isEmpty()) return
        runCatching {
            val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
            if (pcmBytes.isNotEmpty()) {
                val gen = playbackGeneration.get()
                playChannel?.trySend(QueuedAudio(gen, pcmBytes))
            }
        }
    }

    /**
     * 當使用者插話（serverContent.interrupted == true）時，立即清空尚未播放的語音緩衝區
     */
    fun interruptPlayback() {
        playbackGeneration.incrementAndGet()
        playChannel?.let { ch ->
            while (ch.tryReceive().isSuccess) {
                // 清空佇列內舊音訊
            }
        }
        synchronized(trackLock) {
            runCatching {
                audioTrack?.let { track ->
                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.pause()
                        track.flush()
                        totalFramesWritten = 0L
                        track.play()
                    }
                }
            }
        }
    }

    /**
     * 完整停止收音與播音並釋放硬體資源
     */
    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        playbackGeneration.incrementAndGet()

        playChannel?.close()
        playChannel = null

        val rJob = recordJob
        val pJob = playJob
        recordJob = null
        playJob = null

        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        }
        audioRecord = null

        synchronized(trackLock) {
            runCatching {
                audioTrack?.let { track ->
                    if (track.state == AudioTrack.STATE_INITIALIZED) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                    track.release()
                }
            }
            audioTrack = null
            totalFramesWritten = 0L
        }

        engineScope.launch {
            runCatching { rJob?.cancelAndJoin() }
            runCatching { pJob?.cancelAndJoin() }
        }

        configureCommunicationAudioRouting(enable = false)
    }

    /**
     * 設定語音通話模式、自動提升過低的通話音量，並切換至外放喇叭（若未連接耳機）
     */
    @SuppressLint("InlinedApi")
    private fun configureCommunicationAudioRouting(enable: Boolean) {
        runCatching {
            if (enable) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

                val externalHeadsetTypes = setOf(
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_HEADSET
                )
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val hasHeadset = outputs.any { it.type in externalHeadsetTypes }

                if (!hasHeadset) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        }
                        if (speaker != null) {
                            audioManager.setCommunicationDevice(speaker)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.isSpeakerphoneOn = true
                    }

                    // 避免手機系統「通話音量」預設卡在最低第 1 格（導致外放振幅只剩 ~6%）
                    val maxCallVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                    val curCallVol = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                    val targetMinVol = (maxCallVol * 0.7f).toInt().coerceAtLeast(1)
                    if (maxCallVol > 0 && curCallVol < (maxCallVol * 0.5f).toInt()) {
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_VOICE_CALL,
                            targetMinVol,
                            0
                        )
                    }
                }
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
    }
}

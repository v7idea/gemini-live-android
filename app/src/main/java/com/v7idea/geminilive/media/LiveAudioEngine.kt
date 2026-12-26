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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 雙向即時音訊引擎：
 * - 輸入（麥克風）：16,000 Hz, 16-bit PCM, Mono，啟用系統級 VOICE_COMMUNICATION 與硬體回音消除（AEC）。
 * - 輸出（喇叭）：24,000 Hz, 16-bit PCM, Mono，支援使用者插話（interrupted）時毫秒級清空播放佇列。
 */
class LiveAudioEngine(context: Context) {

    companion object {
        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000

        // 每 80ms 送出一包 16kHz 16-bit Mono 音訊 (16000 * 2 bytes * 0.08s = 2560 bytes)
        private const val INPUT_CHUNK_BYTES = 2560

        // 播放切片大小：每 80ms 寫入一次 (24000 * 2 bytes * 0.08s = 3840 bytes)，確保打斷反應極快
        private const val OUTPUT_SLICE_BYTES = 3840
    }

    private data class QueuedAudio(val generation: Long, val pcmBytes: ByteArray)

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isRunning = AtomicBoolean(false)
    private val playbackGeneration = AtomicLong(0L)

    private var recordJob: Job? = null
    private var playJob: Job? = null
    private var playChannel: Channel<QueuedAudio>? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val trackLock = Any()

    /**
     * 啟動雙向收音與播音引擎
     */
    @SuppressLint("MissingPermission")
    fun start(onMicPcmBase64: (String) -> Unit, onError: (String) -> Unit) {
        if (!isRunning.compareAndSet(false, true)) return

        try {
            configureCommunicationAudioRouting(enable = true)

            // 1. 建立 24kHz AudioTrack 播放引擎
            val minPlayBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(OUTPUT_SLICE_BYTES * 2)

            val track = AudioTrack.Builder()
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
                .build()

            track.play()
            synchronized(trackLock) {
                audioTrack = track
            }

            // 2. 建立 16kHz AudioRecord 收音引擎（使用 VOICE_COMMUNICATION 開啟硬體回音消除）
            val minRecBuf = AudioRecord.getMinBufferSize(
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(INPUT_CHUNK_BYTES * 2)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf
            )

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                stop()
                onError("麥克風初始化失敗，請確認錄音權限或是否被其他應用程式佔用。")
                return
            }

            // 掛載硬體回音消除（AEC）與降噪（NS），避免外放喇叭聲音被麥克風吸回造成自我打斷
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
            }

            audioRecord = recorder
            recorder.startRecording()

            // 3. 啟動播放佇列背景協程
            val channel = Channel<QueuedAudio>(Channel.UNLIMITED)
            playChannel = channel
            playJob = engineScope.launch {
                for (item in channel) {
                    if (!isRunning.get() || !isActive) break
                    if (item.generation != playbackGeneration.get()) continue

                    var offset = 0
                    while (offset < item.pcmBytes.size && isRunning.get() && isActive) {
                        if (item.generation != playbackGeneration.get()) break
                        val len = minOf(OUTPUT_SLICE_BYTES, item.pcmBytes.size - offset)
                        synchronized(trackLock) {
                            val activeTrack = audioTrack
                            if (activeTrack != null && activeTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                activeTrack.write(item.pcmBytes, offset, len)
                            }
                        }
                        offset += len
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

        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null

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
        }

        engineScope.launch {
            runCatching { rJob?.cancelAndJoin() }
            runCatching { pJob?.cancelAndJoin() }
        }

        configureCommunicationAudioRouting(enable = false)
    }

    /**
     * 設定語音通話模式並預設切換至外放喇叭（若使用者已插耳機或連藍牙耳機，則維持耳機輸出）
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

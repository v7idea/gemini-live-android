package com.v7idea.geminilive.media

import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Base64
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 前置鏡頭預覽與 1 FPS JPEG 即時擷取元件：
 * - 畫面顯示前置鏡頭即時預覽（PreviewView）。
 * - 當 isStreamingFrames == true（對話進行中）時，每秒擷取 1 張壓縮後的 JPEG Base64 傳送至 Gemini Live。
 */
@Composable
fun FrontCameraPreview(
    isCameraActive: Boolean,
    isStreamingFrames: Boolean,
    onFrameCapturedBase64: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val currentStreaming by rememberUpdatedState(isStreamingFrames)
    val currentOnFrame by rememberUpdatedState(onFrameCapturedBase64)

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val lastSentTimestamp = remember { AtomicLong(0L) }
    val cameraProviderState = remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        val listener = Runnable {
            runCatching {
                cameraProviderState.value = future.get()
            }
        }
        future.addListener(listener, ContextCompat.getMainExecutor(context))

        onDispose {
            runCatching { cameraProviderState.value?.unbindAll() }
            analysisExecutor.shutdown()
        }
    }

    LaunchedEffect(cameraProviderState.value, isCameraActive, lifecycleOwner) {
        val provider = cameraProviderState.value ?: return@LaunchedEffect
        provider.unbindAll()

        if (!isCameraActive) return@LaunchedEffect

        val preview = Preview.Builder().build().also {
            it.surfaceProvider = previewView.surfaceProvider
        }

        val imageAnalysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { analysis ->
                analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    processCameraFrame(
                        imageProxy = imageProxy,
                        shouldSend = currentStreaming,
                        lastSentAt = lastSentTimestamp,
                        onJpegBase64 = currentOnFrame
                    )
                }
            }

        // 優先綁定前置鏡頭（Front Camera），若模擬器無前鏡頭則安全退回後鏡頭
        val selector = if (runCatching { provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        runCatching {
            provider.bindToLifecycle(
                lifecycleOwner,
                selector,
                preview,
                imageAnalysis
            )
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

private fun processCameraFrame(
    imageProxy: ImageProxy,
    shouldSend: Boolean,
    lastSentAt: AtomicLong,
    onJpegBase64: (String) -> Unit
) {
    try {
        if (!shouldSend) return

        val now = System.currentTimeMillis()
        val prev = lastSentAt.get()
        // 節流至 1 FPS（每 1000ms 擷取一張，節省 Token 與頻寬）
        if (now - prev < 1000L || !lastSentAt.compareAndSet(prev, now)) {
            return
        }

        val rawBitmap = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees

        val transformed = transformAndResizeBitmap(rawBitmap, rotation, maxDimension = 512)
        if (transformed !== rawBitmap) {
            rawBitmap.recycle()
        }

        val output = ByteArrayOutputStream()
        transformed.compress(Bitmap.CompressFormat.JPEG, 70, output)
        transformed.recycle()

        val jpegBytes = output.toByteArray()
        if (jpegBytes.isNotEmpty()) {
            val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            onJpegBase64(base64)
        }
    } catch (_: Exception) {
        // 單幀轉換異常略過，不影響相機預覽穩定性
    } finally {
        imageProxy.close()
    }
}

private fun transformAndResizeBitmap(
    source: Bitmap,
    rotationDegrees: Int,
    maxDimension: Int
): Bitmap {
    val rotatedWidth = if (rotationDegrees % 180 == 0) source.width else source.height
    val rotatedHeight = if (rotationDegrees % 180 == 0) source.height else source.width

    val scale = minOf(
        1f,
        maxDimension.toFloat() / maxOf(rotatedWidth, rotatedHeight).coerceAtLeast(1).toFloat()
    )

    val matrix = Matrix().apply {
        if (rotationDegrees != 0) {
            postRotate(rotationDegrees.toFloat())
        }
        if (scale < 1f) {
            postScale(scale, scale)
        }
    }

    return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
}

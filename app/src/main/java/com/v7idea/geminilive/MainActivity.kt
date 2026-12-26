package com.v7idea.geminilive

import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.v7idea.geminilive.ui.MainScreen
import com.v7idea.geminilive.ui.MainViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val uiState by viewModel.uiState.collectAsState()

            // 對話進行期間保持螢幕常亮，並將實體音量鍵綁定至語音通話聲道方便隨時調整音量
            LaunchedEffect(uiState.isSessionStarted) {
                if (uiState.isSessionStarted) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    volumeControlStream = AudioManager.STREAM_VOICE_CALL
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
                }
            }

            MaterialTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // 當使用者將 App 退至背景或準備滑掉時，立即將對話文字同步寫入本機磁碟
        viewModel.onAppBackgrounded()
    }
}

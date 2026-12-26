package com.v7idea.geminilive.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.v7idea.geminilive.media.FrontCameraPreview
import com.v7idea.geminilive.model.ChatMessage
import com.v7idea.geminilive.model.DEFAULT_MODELS
import com.v7idea.geminilive.model.DEFAULT_VOICES
import com.v7idea.geminilive.model.LiveConnectionState
import com.v7idea.geminilive.model.MessageRole

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MainScreen(viewModel: MainViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var pendingStartAfterGrant by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasAudioPermission = result[Manifest.permission.RECORD_AUDIO] ?: hasAudioPermission
        hasCameraPermission = result[Manifest.permission.CAMERA] ?: hasCameraPermission

        if (pendingStartAfterGrant) {
            pendingStartAfterGrant = false
            if (hasAudioPermission && hasCameraPermission) {
                viewModel.startConversation()
            }
        }
    }

    // 首次進入頁面時主動請求麥克風與相機權限，方便立即看到前置鏡頭預覽
    LaunchedEffect(Unit) {
        if (!hasAudioPermission || !hasCameraPermission) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CAMERA
                )
            )
        }
    }

    // 二次確認清除對話框
    if (uiState.showClearConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissClearDialog() },
            title = {
                Text(text = "確認清除紀錄？", fontWeight = FontWeight.Bold)
            },
            text = {
                Text(
                    text = "確定要清除之前所有的對話紀錄、續傳狀態（newHandle）與長期記憶嗎？\n\n清除後將無法復原。"
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmClearHistory() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("確定清除")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissClearDialog() }) {
                    Text("取消")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Gemini Live 即時語音視覺助手",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when (uiState.connectionState) {
                                LiveConnectionState.IDLE -> "待機中"
                                LiveConnectionState.CONNECTING -> "連線中..."
                                LiveConnectionState.ACTIVE -> "對話進行中（麥克風＋前置鏡頭）"
                                LiveConnectionState.RECONNECTING -> "自動續傳連線中..."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (uiState.connectionState == LiveConnectionState.ACTIVE) {
                                Color(0xFF1B873F)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                },
                actions = {
                    TextButton(onClick = { viewModel.toggleSettingsExpanded() }) {
                        Text(if (uiState.isSettingsExpanded) "收合設定" else "API 設定")
                        Icon(
                            imageVector = if (uiState.isSettingsExpanded) {
                                Icons.Default.ExpandLess
                            } else {
                                Icons.Default.ExpandMore
                            },
                            contentDescription = "展開或收合設定"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 1. 可收合的 API Key、模型與聲音挑選區
            AnimatedVisibility(visible = uiState.isSettingsExpanded) {
                SettingsCard(
                    apiKey = uiState.apiKey,
                    selectedVoice = uiState.selectedVoice,
                    selectedModel = uiState.selectedModel,
                    enabled = !uiState.isSessionStarted,
                    onApiKeyChange = viewModel::updateApiKey,
                    onVoiceSelect = viewModel::updateVoice,
                    onModelSelect = viewModel::updateModel
                )
            }

            // 2. 前置鏡頭預覽 ＋ 續傳狀態／長期記憶資訊列
            CameraAndMemoryHeader(
                hasCameraPermission = hasCameraPermission,
                connectionState = uiState.connectionState,
                hasValidHandle = uiState.hasValidHandle,
                longTermFacts = uiState.longTermFacts,
                statusText = uiState.statusText,
                errorText = uiState.errorText,
                onFrameCapturedBase64 = viewModel::onCameraFrameCaptured
            )

            // 3. Gemini 回傳與雙向對話文字視窗
            ConversationWindow(
                messages = uiState.messages,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            )

            // 4. 底部控制列：「開始／關閉」切換按鈕 ＋ 「清除」按鈕
            BottomActionBar(
                isSessionStarted = uiState.isSessionStarted,
                hasAnythingToClear = uiState.messages.isNotEmpty() ||
                    uiState.longTermFacts.isNotEmpty() ||
                    uiState.hasValidHandle,
                onToggleStartStop = {
                    if (uiState.isSessionStarted) {
                        viewModel.stopConversation()
                    } else {
                        if (hasAudioPermission && hasCameraPermission) {
                            viewModel.startConversation()
                        } else {
                            pendingStartAfterGrant = true
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.RECORD_AUDIO,
                                    Manifest.permission.CAMERA
                                )
                            )
                        }
                    }
                },
                onRequestClear = { viewModel.requestClearHistory() }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsCard(
    apiKey: String,
    selectedVoice: String,
    selectedModel: String,
    enabled: Boolean,
    onApiKeyChange: (String) -> Unit,
    onVoiceSelect: (String) -> Unit,
    onModelSelect: (String) -> Unit
) {
    var showApiKey by rememberSaveable { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
        ),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                enabled = enabled,
                singleLine = true,
                label = { Text("Gemini API Key（自備 Key，自動儲存於本機）") },
                placeholder = { Text("貼上 Google AI Studio 產生的 API Key") },
                visualTransformation = if (showApiKey) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showApiKey = !showApiKey }) {
                        Icon(
                            imageVector = if (showApiKey) {
                                Icons.Default.VisibilityOff
                            } else {
                                Icons.Default.Visibility
                            },
                            contentDescription = if (showApiKey) "隱藏 API Key" else "顯示 API Key"
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = "選擇語音音色：",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DEFAULT_VOICES.forEach { voice ->
                    FilterChip(
                        selected = selectedVoice == voice.voiceName,
                        onClick = { onVoiceSelect(voice.voiceName) },
                        enabled = enabled,
                        label = { Text(voice.displayName, fontSize = 12.sp) }
                    )
                }
            }

            Text(
                text = "Live 模型：",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DEFAULT_MODELS.forEach { model ->
                    FilterChip(
                        selected = selectedModel == model.modelId,
                        onClick = { onModelSelect(model.modelId) },
                        enabled = enabled,
                        label = { Text(model.displayName, fontSize = 12.sp) }
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraAndMemoryHeader(
    hasCameraPermission: Boolean,
    connectionState: LiveConnectionState,
    hasValidHandle: Boolean,
    longTermFacts: List<String>,
    statusText: String,
    errorText: String?,
    onFrameCapturedBase64: (String) -> Unit
) {
    val isLive = connectionState == LiveConnectionState.ACTIVE

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 前置鏡頭即時預覽視窗
        Box(
            modifier = Modifier
                .width(108.dp)
                .height(140.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .border(
                    width = if (isLive) 2.dp else 1.dp,
                    color = if (isLive) Color(0xFF1B873F) else MaterialTheme.colorScheme.outlineVariant,
                    shape = RoundedCornerShape(14.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (hasCameraPermission) {
                FrontCameraPreview(
                    isCameraActive = true,
                    isStreamingFrames = isLive,
                    onFrameCapturedBase64 = onFrameCapturedBase64,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "需相機權限",
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 11.sp
                    )
                }
            }

            // 鏡頭串流狀態角標
            Surface(
                color = Color.Black.copy(alpha = 0.6f),
                shape = RoundedCornerShape(bottomEnd = 10.dp),
                modifier = Modifier.align(Alignment.TopStart)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (isLive) Color(0xFF34C759) else Color.Gray)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isLive) "前鏡頭 1FPS" else "前鏡頭待機",
                        color = Color.White,
                        fontSize = 10.sp
                    )
                }
            }
        }

        // 右側：續傳 Handle、長期記憶摘要與即時狀態提示
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusBadge(
                    text = if (hasValidHandle) "newHandle：已就緒" else "newHandle：待建立",
                    highlighted = hasValidHandle
                )
                StatusBadge(
                    text = "長期記憶：${longTermFacts.size} 筆",
                    highlighted = longTermFacts.isNotEmpty()
                )
            }

            Text(
                text = errorText ?: statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (errorText != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            if (longTermFacts.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "最新記憶：${longTermFacts.last()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, highlighted: Boolean) {
    Surface(
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (highlighted) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun ConversationWindow(
    messages: List<ChatMessage>,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val lastMessageTextLen = messages.lastOrNull()?.text?.length ?: 0

    // 當有新訊息或 Gemini 逐字稿正在串流增長時，自動捲動至最新一行
    LaunchedEffect(messages.size, lastMessageTextLen) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        )
    ) {
        if (messages.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "對話文字視窗\n\n點擊下方「開始」後即可直接開口對話，\nGemini 回傳的語音內容會即時顯示於此，\n滑掉或關閉 App 重開後仍會自動保留並接續。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    items = messages,
                    key = { it.id }
                ) { msg ->
                    ChatBubbleItem(message = msg)
                }
            }
        }
    }
}

@Composable
private fun ChatBubbleItem(message: ChatMessage) {
    val isUser = message.role == MessageRole.USER

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Text(
            text = if (isUser) "你" else "Gemini",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
        )

        Surface(
            color = if (isUser) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surface
            },
            tonalElevation = if (isUser) 0.dp else 2.dp,
            shadowElevation = 1.dp,
            shape = RoundedCornerShape(
                topStart = 14.dp,
                topEnd = 14.dp,
                bottomStart = if (isUser) 14.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 14.dp
            ),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Text(
                text = if (message.isStreaming) "${message.text} ▍" else message.text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isUser) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
            )
        }
    }
}

@Composable
private fun BottomActionBar(
    isSessionStarted: Boolean,
    hasAnythingToClear: Boolean,
    onToggleStartStop: () -> Unit,
    onRequestClear: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 主控制按鈕：未開啟時顯示「開始」，開啟後顯示「關閉」，按下關閉後變回「開始」
        Button(
            onClick = onToggleStartStop,
            modifier = Modifier
                .weight(1f)
                .height(54.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isSessionStarted) {
                    Color(0xFFD93025) // 開啟狀態顯示醒目紅色「關閉」
                } else {
                    MaterialTheme.colorScheme.primary // 待機狀態顯示「開始」
                }
            )
        ) {
            Icon(
                imageVector = if (isSessionStarted) Icons.Default.CallEnd else Icons.Default.Mic,
                contentDescription = null
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (isSessionStarted) "關閉" else "開始",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
        }

        // 清除紀錄按鈕（按下前必彈出二次確認視窗）
        OutlinedButton(
            onClick = onRequestClear,
            enabled = hasAnythingToClear,
            modifier = Modifier.height(54.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(
                imageVector = Icons.Default.DeleteOutline,
                contentDescription = "清除紀錄"
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "清除",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

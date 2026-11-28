package com.carwithin.receiver.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.carwithin.receiver.Phase
import com.carwithin.receiver.ReceiverViewModel
import com.carwithin.receiver.UiState
import com.carwithin.receiver.protocol.TouchPoint
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun PlayerScreen(vm: ReceiverViewModel, state: UiState) {
    var hudVisible by remember { mutableStateOf(true) }
    var showStats by remember { mutableStateOf(false) }
    var wakeToken by remember { mutableStateOf(0) }

    LaunchedEffect(wakeToken) {
        hudVisible = true
        delay(4000)
        hudVisible = false
    }

    BackHandler { vm.disconnect() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val aspect = state.format?.aspect ?: (16f / 9f)
            Box(Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = aspect < 1f)) {
                VideoSurface(vm, state.useSurfaceView)
                TouchLayer(
                    onTouches = vm::sendTouches,
                    onWake = { wakeToken++ }
                )
            }
        }

        if (state.phase != Phase.STREAMING) {
            WaitingOverlay(state)
        }

        if (hudVisible) {
            Hud(
                state = state,
                showStats = showStats,
                onClose = { vm.disconnect() },
                onToggleStats = {
                    showStats = !showStats
                    wakeToken++
                }
            )
        }
    }
}

@Composable
private fun VideoSurface(vm: ReceiverViewModel, useSurfaceView: Boolean) {
    if (useSurfaceView) {
        AndroidView(
            factory = { context ->
                SurfaceView(context).apply {
                    setBackgroundColor(android.graphics.Color.BLACK)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            // SurfaceView 的 Surface 归控件所有，别释放
                            vm.attachSurface(holder.surface, releaseOnDetach = false)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            vm.detachSurface()
                        }
                    })
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    } else {
        AndroidView(
            factory = { context ->
                TextureView(context).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            texture: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                            vm.attachSurface(Surface(texture))
                        }

                        override fun onSurfaceTextureSizeChanged(
                            texture: SurfaceTexture,
                            width: Int,
                            height: Int
                        ) {
                        }

                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                            vm.detachSurface()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/**
 * 触摸层：把多指位置归一化后原样发给 CarPlay。
 * 这里不做任何手势识别 —— 缩放、旋转、双指滑动都靠 CarPlay 自己处理。
 */
@Composable
private fun TouchLayer(onTouches: (List<TouchPoint>) -> Unit, onWake: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.pressed && !it.previousPressed }) {
                            onWake()
                        }
                        val width = size.width.toFloat().coerceAtLeast(1f)
                        val height = size.height.toFloat().coerceAtLeast(1f)
                        val points = event.changes
                            .filter { it.pressed }
                            .map { change ->
                                TouchPoint(
                                    id = (change.id.value and 0xFF).toInt(),
                                    x = (change.position.x / width).coerceIn(0f, 1f).toDouble(),
                                    y = (change.position.y / height).coerceIn(0f, 1f).toDouble()
                                )
                            }
                        onTouches(points)
                    }
                }
            }
    )
}

@Composable
private fun WaitingOverlay(state: UiState) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f)),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(state.status, color = Color.White.copy(alpha = 0.9f), fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        Text(
            "请确认 CarWithin 已启动 CarPlay 并打开「局域网接收页」",
            color = Color.White.copy(alpha = 0.45f),
            fontSize = 12.sp
        )
    }
}

@Composable
private fun Hud(
    state: UiState,
    showStats: Boolean,
    onClose: () -> Unit,
    onToggleStats: () -> Unit
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top
        ) {
            DarkChip(text = "‹", onClick = onClose)
            Spacer(Modifier.width(8.dp))

            Column {
                DarkStatus(state)
                if (showStats) {
                    Spacer(Modifier.height(6.dp))
                    StatsPanel(state)
                }
            }

            Spacer(Modifier.weight(1f))
            DarkChip(
                text = if (showStats) "统计 ●" else "统计",
                onClick = onToggleStats
            )
        }
    }
}

@Composable
private fun DarkChip(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(13.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(text, color = Color.White.copy(alpha = 0.95f), fontSize = 13.sp)
    }
}

@Composable
private fun DarkStatus(state: UiState) {
    val label = state.format?.let { format ->
        "${format.name} ${format.width}×${format.height} · ${state.fps}fps · ${state.latencyMs}ms"
    } ?: state.status
    Box(
        Modifier
            .clip(RoundedCornerShape(13.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(label, color = Color.White.copy(alpha = 0.92f), fontSize = 12.sp)
    }
}

@Composable
private fun StatsPanel(state: UiState) {
    Column(
        Modifier
            .clip(RoundedCornerShape(13.dp))
            .background(Color.Black.copy(alpha = 0.62f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        statLine("编码", state.format?.let { "${it.name} ${it.codec}" } ?: "-")
        statLine("画面", state.format?.let { "${it.width}×${it.height} @${it.fps}" } ?: "-")
        statLine("帧率", "收 ${state.fps} fps · 上屏 ${state.renderFps} fps")
        statLine("码率", String.format(Locale.US, "%.1f Mbps", state.mbps))
        statLine("延迟", "${state.latencyMs} ms")
        statLine("同步", if (state.audioClock) "音频主时钟 · 缓冲 ${state.audioBufferMs}ms" else "网络时钟（无伴音）")
        statLine("伴音", "${state.audioPackets} 包")
        statLine("渲染", "${state.rendered} 帧")
        statLine("解码器", state.decoder.ifEmpty { "—" }.take(26))
        statLine("丢帧", "溢出 ${state.dropped} · 迟到 ${state.lateFrames}")
    }
}

@Composable
private fun statLine(title: String, value: String) {
    Row {
        Text(
            title,
            color = Color.White.copy(alpha = 0.5f),
            fontSize = 11.sp,
            modifier = Modifier.width(44.dp)
        )
        Text(value, color = Color.White.copy(alpha = 0.92f), fontSize = 11.sp)
    }
}

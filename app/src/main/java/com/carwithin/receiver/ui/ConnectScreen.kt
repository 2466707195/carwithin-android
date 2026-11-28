package com.carwithin.receiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carwithin.receiver.Phase
import com.carwithin.receiver.ReceiverViewModel
import com.carwithin.receiver.EmulatorInfo
import com.carwithin.receiver.UiState

@Composable
fun ConnectScreen(vm: ReceiverViewModel, state: UiState) {
    Box(Modifier.fillMaxSize()) {
        AuroraBackdrop()
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(
                    "CarWithin 接收端",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Aurora.Ink
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "接收同一 Wi-Fi 下 iPhone 的 CarPlay 画面",
                    fontSize = 12.5.sp,
                    color = Aurora.Muted
                )
            }

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatusCard(state)
                AddressCard(vm, state)
                OptionsCard(vm, state)
                StepsCard()
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun StatusCard(state: UiState) {
    AuroraCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(statusColor(state.phase).copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(statusColor(state.phase))
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(statusTitle(state.phase), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Aurora.Ink)
                Spacer(Modifier.height(3.dp))
                Text(state.status, fontSize = 12.sp, color = Aurora.InkSoft, lineHeight = 17.sp)
            }
        }
    }
}

@Composable
private fun AddressCard(vm: ReceiverViewModel, state: UiState) {
    AuroraCard {
        Text("手机地址", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Aurora.Ink)
        Spacer(Modifier.height(3.dp))
        Text(
            "填 CarWithin「局域网接收页」显示的地址，端口一般不用改。",
            fontSize = 12.sp,
            color = Aurora.Muted
        )
        Spacer(Modifier.height(10.dp))

        AuroraField(
            value = state.host,
            onValueChange = vm::setHost,
            placeholder = "192.168.1.20",
            keyboardType = KeyboardType.Decimal,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AuroraField(
                value = state.port,
                onValueChange = vm::setPort,
                placeholder = "9888",
                keyboardType = KeyboardType.Number,
                prefix = "端口",
                modifier = Modifier.width(150.dp)
            )
            Spacer(Modifier.width(8.dp))
            AuroraSmallButton(
                text = if (state.scanning) "扫描中…" else "扫描局域网",
                enabled = !state.scanning,
                onClick = vm::scanLan
            )
        }

        if (EmulatorInfo.isEmulator(LocalContext.current)) {
            Spacer(Modifier.height(8.dp))
            Text(
                "检测到模拟器：模拟器的虚拟网络扫不到局域网设备，请直接在上面的地址栏手填手机 IP。",
                fontSize = 12.sp,
                color = Aurora.Warning,
                lineHeight = 17.sp
            )
        }

        if (state.scanResults.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            state.scanResults.forEach { host ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Aurora.Brand.copy(alpha = 0.07f))
                        .clickable { vm.connect(host) }
                        .padding(horizontal = 12.dp, vertical = 11.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(host, fontSize = 14.sp, color = Aurora.Ink, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text("连接", fontSize = 12.sp, color = Aurora.Brand)
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        } else if (state.scanning) {
            Spacer(Modifier.height(8.dp))
            Text("正在扫描本机网段，找到的手机会显示在这里…", fontSize = 12.sp, color = Aurora.Muted)
        }

        Spacer(Modifier.height(12.dp))
        AuroraButton(text = "连接", onClick = { vm.connect() })

        if (state.recents.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Aurora.Line.copy(alpha = 0.7f)))
            Spacer(Modifier.height(10.dp))
            Text("最近使用", fontSize = 11.sp, color = Aurora.Muted)
            state.recents.forEach { host ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        host,
                        fontSize = 14.sp,
                        color = Aurora.Ink,
                        modifier = Modifier
                            .weight(1f)
                            .clickable { vm.connect(host) }
                            .padding(vertical = 10.dp)
                    )
                    Text(
                        "移除",
                        fontSize = 11.sp,
                        color = Aurora.Muted,
                        modifier = Modifier
                            .clickable { vm.forget(host) }
                            .padding(start = 12.dp, top = 10.dp, bottom = 10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun OptionsCard(vm: ReceiverViewModel, state: UiState) {
    AuroraCard {
        Text("显示与声音", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Aurora.Ink)
        Spacer(Modifier.height(10.dp))
        AuroraToggleRow(
            title = "接收伴音",
            detail = "iPhone 的「声音」要设成「随画面传输（Wi-Fi）」才有声；开启后按音频实际出声时刻对齐画面。",
            checked = state.audioEnabled,
            onChange = vm::setAudioEnabled
        )
        Spacer(Modifier.height(12.dp))
        AuroraToggleRow(
            title = "优先 H.265",
            detail = "更省带宽；设备解不动会自动退回 H.264 重连。",
            checked = state.preferHevc,
            onChange = vm::setPreferHevc
        )
        Spacer(Modifier.height(14.dp))
        Text("画质上限", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Aurora.Ink)
        Spacer(Modifier.height(3.dp))
        Text(
            "画面卡顿时调低一档：手机会按更小的分辨率编码，解码压力直接下降。",
            fontSize = 12.sp,
            color = Aurora.Muted,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QualityChip("跟随屏幕", state.quality == 0) { vm.setQuality(0) }
            QualityChip("720p", state.quality == 1) { vm.setQuality(1) }
            QualityChip("540p", state.quality == 2) { vm.setQuality(2) }
        }
        Spacer(Modifier.height(14.dp))
        AuroraToggleRow(
            title = "SurfaceView 渲染",
            detail = "绕过 Compose 合成层，模拟器/低端机上明显更快；真机一般不用开。画面异常时关掉。",
            checked = state.useSurfaceView,
            onChange = vm::setUseSurfaceView
        )
    }
}

@Composable
private fun QualityChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Aurora.Brand.copy(alpha = 0.12f) else Color.White)
            .border(
                1.dp,
                if (selected) Aurora.Brand else Aurora.Line,
                RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) Aurora.Brand else Aurora.Ink
        )
    }
}

@Composable
private fun StepsCard() {
    AuroraCard {
        Text("怎么用", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Aurora.Ink)
        Spacer(Modifier.height(10.dp))
        step(1, "iPhone 打开 CarWithin，按提示保存 Wi-Fi 后点「启动 CarPlay」。")
        step(2, "「设置 → 当前输出」选「浏览器」，「输出设置」里打开「局域网接收页」。")
        step(3, "两台设备连同一 Wi-Fi，把 App 显示的 HTTP 地址填到上面。")
        step(4, "点「连接」，出画面后直接在画面上滑动、点按，触控会回传给 CarPlay。")
    }
}

@Composable
private fun step(index: Int, text: String) {
    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(Aurora.Brand),
            contentAlignment = Alignment.Center
        ) {
            Text("$index", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        Spacer(Modifier.width(8.dp))
        Text(text, fontSize = 12.sp, color = Aurora.InkSoft, lineHeight = 17.sp)
    }
}

private fun statusTitle(phase: Phase): String = when (phase) {
    Phase.IDLE -> "等待连接"
    Phase.CONNECTING -> "正在连接"
    Phase.WAITING -> "已连接，等待画面"
    Phase.STREAMING -> "正在接收"
    Phase.FAILED -> "连接失败"
}

private fun statusColor(phase: Phase): Color = when (phase) {
    Phase.IDLE -> Aurora.Muted
    Phase.CONNECTING -> Aurora.Warning
    Phase.WAITING -> Aurora.Info
    Phase.STREAMING -> Aurora.Success
    Phase.FAILED -> Aurora.Danger
}

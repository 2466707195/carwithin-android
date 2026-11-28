package com.carwithin.receiver

import android.app.Application
import android.content.Context
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carwithin.receiver.media.AudioPlayer
import com.carwithin.receiver.media.PlaybackClock
import com.carwithin.receiver.media.VideoDecoder
import com.carwithin.receiver.net.LanScanner
import com.carwithin.receiver.protocol.CWParser
import com.carwithin.receiver.protocol.TouchPoint
import com.carwithin.receiver.protocol.VideoFormatInfo
import com.carwithin.receiver.protocol.VideoFrame
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

enum class Phase { IDLE, CONNECTING, WAITING, STREAMING, FAILED }

data class UiState(
    val host: String = "",
    val port: String = "9888",
    val audioEnabled: Boolean = true,
    val preferHevc: Boolean = false,
    /** 0=跟随屏幕 1=最高 720p 2=最高 540p（弱设备降规格换流畅） */
    val quality: Int = 0,
    /** 用 SurfaceView 渲染：绕过 Compose 合成，模拟器上快很多 */
    val useSurfaceView: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val status: String = "未连接",
    val format: VideoFormatInfo? = null,
    val fps: Int = 0,
    val latencyMs: Int = 0,
    val mbps: Double = 0.0,
    val dropped: Int = 0,
    val lateFrames: Int = 0,
    val rendered: Int = 0,
    val renderFps: Int = 0,
    val decoder: String = "",
    val audioPackets: Int = 0,
    val audioBufferMs: Int = 0,
    val audioClock: Boolean = false,
    val scanning: Boolean = false,
    val scanResults: List<String> = emptyList(),
    val recents: List<String> = emptyList()
) {
    val active: Boolean
        get() = phase == Phase.CONNECTING || phase == Phase.WAITING || phase == Phase.STREAMING
}

class ReceiverViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("carwithin", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        UiState(
            host = prefs.getString(KEY_HOST, "") ?: "",
            port = prefs.getString(KEY_PORT, "9888") ?: "9888",
            audioEnabled = prefs.getBoolean(KEY_AUDIO, true),
            preferHevc = prefs.getBoolean(KEY_HEVC, false),
            quality = prefs.getInt(KEY_QUALITY, 0),
            useSurfaceView = prefs.getBoolean(KEY_SURFACE_VIEW, EmulatorInfo.isEmulator(app)),
            recents = prefs.getString(KEY_RECENTS, "")?.split("\n")?.filter { it.isNotBlank() } ?: emptyList()
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val clock = PlaybackClock()
    private val video = VideoDecoder()
    private val audio = AudioPlayer()
    private val viewerId: String = prefs.getString(KEY_VIEWER, null)
        ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_VIEWER, it).apply() }

    private var socket: WebSocket? = null
    private var httpClient: OkHttpClient? = null
    private var surface: Surface? = null
    private var ownsSurface = true

    private var wantsConnection = false
    private var readySent = false
    private var audioSubscribed = false
    private var audioAvailable = false
    private var pendingFormat: VideoFormatInfo? = null

    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var loopJob: Job? = null

    private var displayWidth = 0
    private var displayHeight = 0
    private var displayDensity = 0f
    private var displayHz = 60f
    private var lastSentWidth = 0
    private var lastSentHeight = 0

    private var networkServerUs = 0L
    private var networkLocalNanos = 0L
    private var hasNetworkClock = false

    private var lastKeyframeRequestAt = 0L
    private var lastFrameAt = 0L
    private var connectedAt = 0L

    /** H.265 参数集形式：false=Annex-B 裸 NAL，true=整条 hvcC。解不出图时自动换一种再试。 */
    private var preferConfigRecordCsd = false
    private var h264FallbackTried = false

    /** 自己排的上屏节奏（本地 ns）。0 表示需要重锚。 */
    private var pacingNanos = 0L
    private var frameIntervalNanos = 66_666_667L

    private var framesReceived = 0L
    private var bytesReceived = 0L
    private var tickFrames = 0L
    private var tickBytes = 0L
    private var tickAt = 0L
    private var tickRendered = 0L
    private var latencySamples = ArrayList<Long>()

    init {
        video.onFatalError = { reason ->
            _state.update { it.copy(status = "解码异常：$reason") }
            requestKeyframe("解码异常")
        }
    }

    // ---------------------------------------------------------------- 设置

    fun setHost(value: String) {
        _state.update { it.copy(host = value) }
        prefs.edit().putString(KEY_HOST, value).apply()
    }

    fun setPort(value: String) {
        _state.update { it.copy(port = value) }
        prefs.edit().putString(KEY_PORT, value).apply()
    }

    fun setAudioEnabled(enabled: Boolean) {
        _state.update { it.copy(audioEnabled = enabled) }
        prefs.edit().putBoolean(KEY_AUDIO, enabled).apply()
        updateAudioSubscription()
    }

    fun setPreferHevc(enabled: Boolean) {
        _state.update { it.copy(preferHevc = enabled) }
        prefs.edit().putBoolean(KEY_HEVC, enabled).apply()
    }

    fun setQuality(level: Int) {
        _state.update { it.copy(quality = level) }
        prefs.edit().putInt(KEY_QUALITY, level).apply()
        sendDisplay(force = true)
    }

    fun setUseSurfaceView(enabled: Boolean) {
        _state.update { it.copy(useSurfaceView = enabled) }
        prefs.edit().putBoolean(KEY_SURFACE_VIEW, enabled).apply()
    }

    fun forget(host: String) {
        val updated = _state.value.recents.filter { it != host }
        _state.update { it.copy(recents = updated) }
        prefs.edit().putString(KEY_RECENTS, updated.joinToString("\n")).apply()
    }

    // ---------------------------------------------------------------- 生命周期

    fun attachDisplay(widthPx: Int, heightPx: Int, density: Float, hz: Float) {
        val changed = widthPx != displayWidth || heightPx != displayHeight
        displayWidth = widthPx
        displayHeight = heightPx
        displayDensity = density
        displayHz = hz
        if (changed) sendDisplay(force = false)
    }

    /**
     * @param releaseOnDetach 这个 Surface 是不是我们自己 new 出来的。
     *   TextureView 的 Surface 要我们释放；SurfaceView 的 holder.surface 属于控件，不能碰。
     */
    fun attachSurface(target: Surface, releaseOnDetach: Boolean = true) {
        if (surface !== target) {
            video.release()
            if (ownsSurface) surface?.release()
        }
        surface = target
        ownsSurface = releaseOnDetach
        val format = pendingFormat ?: return
        startDecoder(format)
    }

    fun detachSurface() {
        video.release()
        if (ownsSurface) surface?.release()
        surface = null
        ownsSurface = true
    }

    fun resumeIfNeeded() {
        if (wantsConnection && socket == null) {
            reconnectAttempt = 0
            open()
        }
    }

    fun disconnect() {
        wantsConnection = false
        reconnectJob?.cancel()
        reconnectJob = null
        closeSocket()
        video.release()
        audio.release()
        pendingFormat = null
        _state.update { it.copy(phase = Phase.IDLE, status = "未连接", format = null) }
    }

    fun connect(address: String? = null) {
        val target = (address ?: _state.value.host).trim()
        if (target.isEmpty()) {
            _state.update { it.copy(phase = Phase.FAILED, status = "先填写运行 CarWithin 的 iPhone 的 IP 地址") }
            return
        }
        if (target != _state.value.host) {
            setHost(target)
            prefs.edit().putString(KEY_HOST, target).apply()
        }
        remember(target)
        wantsConnection = true
        reconnectAttempt = 0
        preferConfigRecordCsd = false
        h264FallbackTried = false
        open()
    }

    // ---------------------------------------------------------------- 扫描

    fun scanLan() {
        if (_state.value.scanning) return
        _state.update { it.copy(scanning = true, scanResults = emptyList()) }
        viewModelScope.launch {
            val port = _state.value.port.toIntOrNull() ?: 9888
            val found = LinkedHashSet<String>()
            LanScanner.scan(port) { host ->
                if (found.add(host)) {
                    _state.update { it.copy(scanResults = found.toList()) }
                }
            }
            _state.update { it.copy(scanning = false) }
        }
    }

    // ---------------------------------------------------------------- 连接

    private fun open() {
        closeSocket()
        clock.reset()
        video.release()
        pendingFormat = null
        readySent = false
        audioSubscribed = false
        hasNetworkClock = false
        pacingNanos = 0L
        resetCounters()

        _state.update { it.copy(phase = Phase.CONNECTING, status = "正在连接…", format = null) }
        connectedAt = System.currentTimeMillis()

        val host = _state.value.host
        val port = _state.value.port.toIntOrNull() ?: 9888
        val url = "ws://$host:$port/stream"

        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
        httpClient = client

        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, listener)
        startLoop()
        _state.update { it.copy(status = "正在连接 $host:$port…") }
    }

    private fun closeSocket() {
        loopJob?.cancel()
        loopJob = null
        val current = socket
        socket = null
        try {
            current?.close(1000, null)
        } catch (_: Throwable) {
        }
        try {
            httpClient?.dispatcher?.executorService?.shutdown()
        } catch (_: Throwable) {
        }
        httpClient = null
    }

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            _state.update { it.copy(status = "已连接，正在等待画面") }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (socket !== webSocket) return
            handleText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (socket !== webSocket) return
            handleBinary(bytes.toByteArray())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            handleClosed(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleClosed(webSocket)
        }
    }

    private fun handleClosed(from: WebSocket) {
        // 只处理「当前这条」连接的回调，旧连接迟到的失败不会把新连接也拆掉。
        if (socket !== from) return
        socket = null
        video.release()
        audio.release()
        pendingFormat = null
        readySent = false
        clock.reset()

        if (!wantsConnection) {
            _state.update { it.copy(phase = Phase.IDLE, status = "未连接", format = null) }
            return
        }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        val delayMs = minOf(6000L, (500.0 * 2.0.pow(minOf(reconnectAttempt, 4))).toLong())
        reconnectAttempt++
        _state.update {
            it.copy(phase = Phase.CONNECTING, status = "连接中断，${delayMs / 1000.0} 秒后重连…")
        }
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            delay(delayMs)
            if (wantsConnection && socket == null) open()
        }
    }

    // ---------------------------------------------------------------- 消息

    private fun handleText(text: String) {
        if (!readySent) {
            readySent = true
            send(
                JSONObject()
                    .put("type", "ready")
                    .put("decoder", "webcodecs")
                    .put("viewer", viewerId)
                    .put("audioClock", true)
            )
        }

        val json = try {
            JSONObject(text)
        } catch (t: Throwable) {
            return
        }
        when (json.optString("type")) {
            "hello" -> {
                audioAvailable = json.optBoolean("audio", false)
                updateAudioSubscription()
                sendDisplay(force = true)
            }

            "status" -> {
                if (_state.value.phase != Phase.STREAMING) {
                    _state.update { it.copy(status = json.optString("text", it.status)) }
                }
            }

            "format" -> {
                val codec = json.optString("codec")
                if (codec.isEmpty()) return
                val record = json.optString("description").takeIf { it.isNotEmpty() }?.let {
                    try {
                        android.util.Base64.decode(it, android.util.Base64.DEFAULT)
                    } catch (t: Throwable) {
                        null
                    }
                }
                val format = VideoFormatInfo(
                    codec = codec,
                    name = json.optString("name", codec),
                    width = json.optInt("width", 1280),
                    height = json.optInt("height", 720),
                    fps = json.optInt("fps", 30),
                    decoderRecord = record
                )
                onFormat(format)
            }

            "pong" -> {
                val t0 = json.optDouble("t0", Double.NaN)
                val s = json.optDouble("s", Double.NaN)
                if (!t0.isNaN() && !s.isNaN()) {
                    val nowUs = System.nanoTime() / 1000.0
                    val rttUs = nowUs - t0
                    networkServerUs = s.toLong()
                    networkLocalNanos = ((nowUs - rttUs / 2.0) * 1000.0).toLong()
                    hasNetworkClock = true
                }
            }
        }
    }

    private fun onFormat(format: VideoFormatInfo) {
        pendingFormat = format
        frameIntervalNanos = if (format.fps in 1..120) 1_000_000_000L / format.fps else 66_666_667L
        pacingNanos = 0L
        _state.update { it.copy(format = format, status = "正在解码 ${format.name}…") }
        if (surface != null) startDecoder(format)
    }

    private fun startDecoder(format: VideoFormatInfo) {
        val target = surface ?: return
        if (video.configure(format, target, preferConfigRecordCsd)) {
            _state.update { it.copy(phase = Phase.WAITING) }
            return
        }
        if (format.isHevc && !preferConfigRecordCsd) {
            // Annex-B 形式被拒，换整条 hvcC 再试一次
            preferConfigRecordCsd = true
            if (video.configure(format, target, true)) {
                _state.update { it.copy(phase = Phase.WAITING) }
                return
            }
        }
        if (format.isHevc && _state.value.preferHevc) {
            setPreferHevc(false)
            _state.update { it.copy(status = "H.265 解码不支持，已切回 H.264 重连…", phase = Phase.CONNECTING) }
            viewModelScope.launch {
                delay(800)
                open()
            }
            return
        }
        _state.update {
            it.copy(phase = Phase.FAILED, status = "无法解码 ${format.codec}，请在 CarWithin 改用 H.264")
        }
    }

    private fun handleBinary(data: ByteArray) {
        if (data.isEmpty()) return
        val tag = data[0].toInt() and 0xFF

        if (tag == 3) {
            if (!_state.value.audioEnabled || !audioSubscribed) return
            val packet = CWParser.audio(data) ?: return
            audio.enqueue(packet)
            return
        }

        val frame = CWParser.video(data) ?: return
        framesReceived++
        bytesReceived += frame.sample.size + 9

        if (clock.isReady) {
            val localUs = clock.localNanosFor(frame.timestampUs) / 1000
            val latency = System.nanoTime() / 1000 - localUs
            if (latency > -50_000 && latency < 5_000_000) {
                synchronized(latencySamples) {
                    latencySamples.add(latency)
                    if (latencySamples.size > 120) latencySamples.clear()
                }
            }
        }

        lastFrameAt = System.currentTimeMillis()
        frame.ptsUs = nextPtsFor()
        video.submit(frame)

        if (_state.value.phase != Phase.STREAMING) {
            reconnectAttempt = 0
            val format = pendingFormat
            _state.update {
                it.copy(
                    phase = Phase.STREAMING,
                    status = format?.summary ?: "正在接收"
                )
            }
        }
    }

    /**
     * 决定这一帧什么时候上屏，返回给解码器的 PTS（µs）。
     *
     * 节奏由接收端自己排：目标 = max(上一帧目标 + 帧间隔, 现在 + 抖动缓冲)。
     * 抖动缓冲跟音频缓冲深度挂钩 —— 声音晚多久出声，画面就晚多久上屏，
     * 既匀速、又不跑偏口型，延迟也不会越堆越大。
     */
    private fun nextPtsFor(): Long {
        val now = System.nanoTime()

        val audioLead = if (audio.running) audio.bufferMs.toLong() * 1_000_000L else 0L
        val jitter = (if (audioLead > 0L) audioLead + 40_000_000L else 90_000_000L)
            .coerceIn(60_000_000L, 400_000_000L)
        val floor = now + jitter

        var target = if (pacingNanos == 0L) floor else maxOf(pacingNanos, floor)
        // 队列堆太深就重锚：宁可跳一下，也不要越拖越久。
        if (target > now + 400_000_000L) target = floor

        pacingNanos = target + frameIntervalNanos
        return target / 1000L
    }

    // ---------------------------------------------------------------- 定时任务
    private fun startLoop() {
        loopJob?.cancel()
        tickAt = System.currentTimeMillis()
        tickFrames = framesReceived
        tickBytes = bytesReceived
        tickRendered = video.renderedFrames.toLong()
        loopJob = viewModelScope.launch {
            var counter = 0
            while (true) {
                delay(250)
                if (socket == null || !readySent) continue

                // 1) 优先用音频实际出声时刻校准（音画同步的关键）
                val synced = audio.syncTo(clock)
                // 2) 没有音频输出时，退回 ping/pong 估算的网络时钟
                if (!synced && hasNetworkClock) {
                    clock.syncFromNetwork(networkServerUs, networkLocalNanos)
                }

                counter++
                if (counter % 4 == 0) {
                    send(JSONObject().put("type", "ping").put("t0", System.nanoTime() / 1000.0))
                    updateStats()
                    watchdog()
                }
            }
        }
    }

    private fun updateStats() {
        val now = System.currentTimeMillis()
        val elapsed = max((now - tickAt).toDouble() / 1000.0, 0.001)
        val fps = ((framesReceived - tickFrames) / elapsed).toInt()
        val renderFps = ((video.renderedFrames - tickRendered) / elapsed).toInt().coerceAtLeast(0)
        tickRendered = video.renderedFrames.toLong()
        val mbps = (bytesReceived - tickBytes) * 8.0 / 1_000_000.0 / elapsed
        tickAt = now
        tickFrames = framesReceived
        tickBytes = bytesReceived

        val latency: Int = synchronized(latencySamples) {
            if (latencySamples.isEmpty()) {
                0
            } else {
                latencySamples.sort()
                (latencySamples[latencySamples.size / 2] / 1000).toInt()
            }
        }
        synchronized(latencySamples) { latencySamples.clear() }

        _state.update {
            it.copy(
                fps = fps,
                mbps = mbps,
                latencyMs = latency,
                dropped = video.overflowDrops,
                lateFrames = video.lateFrames,
                rendered = video.renderedFrames,
                renderFps = renderFps,
                decoder = video.decoderName,
                audioPackets = audio.packets,
                audioBufferMs = audio.bufferMs,
                audioClock = clock.usesAudioClock
            )
        }
    }

    private fun watchdog() {
        val now = System.currentTimeMillis()
        if (lastFrameAt > 0 && now - lastFrameAt > 2500) {
            requestKeyframe("长时间无画面")
        } else if (lastFrameAt == 0L && now - connectedAt > 6000) {
            requestKeyframe("等待关键帧")
            if (now - connectedAt > 10000 && _state.value.phase == Phase.WAITING) {
                _state.update { it.copy(status = "已连接但没有画面，正在请求关键帧…") }
            }
        }
        checkDecodeHealth()
    }

    /**
     * 「帧在进、画面不出」的自愈：喂了足够多帧却一帧都没渲染出来，
     * 依次换 H.265 参数集形式、再退回 H.264。每步只做一次，避免无限重连。
     */
    private fun checkDecodeHealth() {
        val format = pendingFormat ?: return
        if (video.renderedFrames > 0) return
        if (video.submittedFrames < 10) return

        if (format.isHevc && !preferConfigRecordCsd) {
            preferConfigRecordCsd = true
            _state.update { it.copy(status = "H.265 没有出图，换一种参数集形式重试…") }
            surface?.let { startDecoder(format) }
            return
        }
        if (format.isHevc && !h264FallbackTried) {
            h264FallbackTried = true
            setPreferHevc(false)
            _state.update {
                it.copy(status = "H.265 在这台设备上出不了画面，正在切 H.264 重连（也可在 CarWithin 里直接把编码改成 H.264）")
            }
            viewModelScope.launch {
                delay(600)
                open()
            }
            return
        }
        _state.update {
            it.copy(status = "解码器没有输出（${video.decoderName}），可在 CarWithin 调低分辨率或改 H.264 再试")
        }
    }

    // ---------------------------------------------------------------- 发送

    private fun send(json: JSONObject) {
        val target = socket ?: return
        target.send(json.toString())
    }

    private fun sendDisplay(force: Boolean) {
        if (!readySent || displayWidth <= 0 || displayHeight <= 0) return
        if (!force && abs(displayWidth - lastSentWidth) < 8 && abs(displayHeight - lastSentHeight) < 8) {
            return
        }
        val limited = limitedSize(displayWidth, displayHeight)
        lastSentWidth = limited.first
        lastSentHeight = limited.second
        send(
            JSONObject()
                .put("type", "display")
                .put("w", limited.first)
                .put("h", limited.second)
                .put("dpr", displayDensity.toDouble())
                .put("sw", displayWidth)
                .put("sh", displayHeight)
                .put("hz", displayHz.toDouble())
                .put("h265", _state.value.preferHevc)
                .put("fullscreen", true)
                .put("ua", "CarWithinReceiver/1.0 (Android)")
        )
    }

    /** 按用户选的画质上限等比缩小上报尺寸，手机就会按这个规格编码。 */
    private fun limitedSize(width: Int, height: Int): Pair<Int, Int> {
        val limit = when (_state.value.quality) {
            1 -> 1280 to 720
            2 -> 960 to 540
            else -> return width to height
        }
        if (width <= limit.first && height <= limit.second) return width to height
        val scale = minOf(limit.first.toFloat() / width, limit.second.toFloat() / height)
        return maxOf(160, (width * scale).toInt()) to maxOf(160, (height * scale).toInt())
    }

    private fun updateAudioSubscription() {
        if (!readySent) return
        val wanted = _state.value.audioEnabled && audioAvailable
        if (wanted == audioSubscribed) return
        audioSubscribed = wanted
        send(JSONObject().put("type", "audio").put("enabled", wanted))
        if (!wanted) audio.release()
    }

    fun requestKeyframe(reason: String) {
        if (!readySent) return
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestAt < 1000) return
        lastKeyframeRequestAt = now
        send(JSONObject().put("type", "keyframe").put("reason", reason.take(40)))
    }

    fun sendTouches(points: List<TouchPoint>) {
        if (!readySent) return
        val array = JSONArray()
        for (point in points) {
            array.put(
                JSONObject()
                    .put("id", point.id)
                    .put("x", (point.x * 10_000).toInt() / 10_000.0)
                    .put("y", (point.y * 10_000).toInt() / 10_000.0)
            )
        }
        val json = JSONObject().put("type", "touches").put("points", array)
        send(json)
    }

    // ---------------------------------------------------------------- 杂项

    private fun remember(address: String) {
        val updated = ArrayList<String>()
        updated.add(address)
        for (item in _state.value.recents) {
            if (item != address && updated.size < 6) updated.add(item)
        }
        _state.update { it.copy(recents = updated) }
        prefs.edit().putString(KEY_RECENTS, updated.joinToString("\n")).apply()
    }

    private fun resetCounters() {
        framesReceived = 0
        bytesReceived = 0
        tickFrames = 0
        tickBytes = 0
        lastFrameAt = 0
        synchronized(latencySamples) { latencySamples.clear() }
        _state.update {
            it.copy(fps = 0, mbps = 0.0, latencyMs = 0, dropped = 0, lateFrames = 0, audioPackets = 0)
        }
    }

    override fun onCleared() {
        disconnect()
        video.release()
        audio.shutdown()
        super.onCleared()
    }

    private companion object {
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_AUDIO = "audio"
        const val KEY_HEVC = "hevc"
        const val KEY_QUALITY = "quality"
        const val KEY_SURFACE_VIEW = "surfaceView"
        const val KEY_RECENTS = "recents"
        const val KEY_VIEWER = "viewer"
    }
}

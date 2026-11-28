package com.carwithin.receiver.media

import kotlin.math.abs

/**
 * 音画同步的主时钟。
 *
 * 核心约定：所有时间戳都是「服务端单调时钟 µs」（CarWithin 的到达时间）。
 * 这里维护一条映射：serverUs → 本地 System.nanoTime()。
 *
 * - 有伴音时，由**音频实际出声的时刻**来定这条映射（AudioTrack.getTimestamp 拿到的
 *   是「第 N 帧在什么时刻被播出去」），视频再按同一条映射定时渲染，于是画面正好
 *   落在它对应那段声音被听到的瞬间 —— 这才是真正的音画同步，不是「两个都快点播」。
 * - 没有伴音时，退化成 ping/pong 估算的网络时钟。
 */
class PlaybackClock {

    @Volatile
    private var shiftNanos: Long = 0

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var lastAudioSyncAt: Long = 0

    val isReady: Boolean
        get() = ready

    val usesAudioClock: Boolean
        get() = lastAudioSyncAt > 0 && System.nanoTime() - lastAudioSyncAt < 2_000_000_000L

    fun localNanosFor(serverUs: Long): Long = serverUs * 1_000L + shiftNanos

    /**
     * 用音频锚点校准。偏差小于 80ms 时慢慢追（避免画面抖动），
     * 超过就直接对齐（例如刚开始播、或者网络抖动把时钟甩开）。
     */
    fun syncFromAudio(serverUs: Long, localNanos: Long) {
        val target = localNanos - serverUs * 1_000L
        lastAudioSyncAt = System.nanoTime()
        if (!ready) {
            shiftNanos = target
            ready = true
            return
        }
        val diff = target - shiftNanos
        shiftNanos = if (abs(diff) > 80_000_000L) target else shiftNanos + diff / 4
    }

    /** 没有伴音时的退路：ping/pong 估算出来的网络时钟。 */
    fun syncFromNetwork(serverUs: Long, localNanos: Long) {
        if (usesAudioClock) return
        val target = localNanos - serverUs * 1_000L
        if (!ready) {
            shiftNanos = target
            ready = true
            return
        }
        val diff = target - shiftNanos
        shiftNanos = if (abs(diff) > 300_000_000L) target else shiftNanos + diff / 8
    }

    fun reset() {
        ready = false
        shiftNanos = 0
        lastAudioSyncAt = 0
    }
}

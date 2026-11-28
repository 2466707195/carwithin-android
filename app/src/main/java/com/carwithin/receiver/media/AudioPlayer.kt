package com.carwithin.receiver.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import com.carwithin.receiver.protocol.AudioPacket
import java.util.ArrayDeque

/**
 * 伴音输出：AudioTrack 流式播放 PCM16。
 *
 * 这里同时承担「同步基准」的职责。`AudioTrack.getTimestamp()` 会告诉我们
 * 「第 N 帧正在第 T 纳秒被播出去」，把帧号换算回服务端时间戳，就得到了一条
 * **音频实际出声时刻**的映射，视频侧按同一条映射排期即可。
 */
class AudioPlayer {

    private val lock = Any()
    private var track: AudioTrack? = null
    private var sampleRate = 0
    private var channels = 0
    private var framesWritten = 0L

    /** 每包一条：[起始帧号, 该包的服务端时间戳] */
    private val anchors = ArrayDeque<LongArray>()

    private val thread = HandlerThread("cw-audio").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    var packets: Int = 0
        private set

    @Volatile
    var bufferMs: Int = 0
        private set

    @Volatile
    var running: Boolean = false
        private set

    fun enqueue(packet: AudioPacket) {
        handler.post {
            ensureTrack(packet.sampleRate, packet.channels)
            val target = track ?: return@post
            val written = try {
                target.write(packet.payload, 0, packet.payload.size)
            } catch (t: Throwable) {
                -1
            }
            if (written <= 0) return@post

            val frames = written / (2 * packet.channels)
            if (frames <= 0) return@post
            synchronized(lock) {
                if (sampleRate <= 0) return@post
                anchors.addLast(longArrayOf(framesWritten, packet.timestampUs))
                framesWritten += frames
                while (anchors.size > 150) anchors.removeFirst()
            }
            packets++
        }
    }

    /**
     * 用音频当前播放位置校准主时钟。返回 false 表示这次拿不到锚点
     * （还没出声 / 设备不支持 getTimestamp），调用方应退回网络时钟。
     */
    fun syncTo(clock: PlaybackClock): Boolean {
        val target = track ?: return false
        if (target.playState != AudioTrack.PLAYSTATE_PLAYING) return false

        val stamp = AudioTimestamp()
        val ok = try {
            target.getTimestamp(stamp)
        } catch (t: Throwable) {
            false
        }
        if (!ok) return false

        val streamUs = frameToTimestamp(stamp.framePosition) ?: return false
        if (streamUs <= 0L) return false

        clock.syncFromAudio(streamUs, stamp.nanoTime)

        val rate = sampleRate
        if (rate > 0) {
            val queuedFrames = framesWritten - stamp.framePosition
            bufferMs = (queuedFrames * 1000L / rate).toInt().coerceIn(0, 4000)
        }
        return true
    }

    /** 只停播放通道，线程留着 —— 断线重连还要接着用。 */
    fun release() {
        releaseTrack()
    }

    /** 彻底退出（ViewModel 销毁时）。 */
    fun shutdown() {
        releaseTrack()
        thread.quitSafely()
    }

    private fun frameToTimestamp(framePosition: Long): Long? {
        synchronized(lock) {
            if (anchors.isEmpty() || sampleRate <= 0) return null
            var anchor: LongArray? = null
            for (item in anchors) {
                if (item[0] <= framePosition) anchor = item else break
            }
            val base = anchor ?: anchors.first()
            val delta = framePosition - base[0]
            return base[1] + delta * 1_000_000L / sampleRate
        }
    }

    private fun ensureTrack(rate: Int, channelCount: Int) {
        if (rate <= 0 || channelCount <= 0) return
        if (track != null && sampleRate == rate && channels == channelCount) return

        releaseTrack()

        val channelMask = if (channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            rate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        // 约 150ms 缓冲：够扛住网络抖动，又不至于让口型明显对不上。
        val target = maxOf(minBuffer, rate * channelCount * 2 * 150 / 1000)

        val built = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(target)
                .build()
        } catch (t: Throwable) {
            return
        }

        try {
            built.play()
        } catch (t: Throwable) {
            built.release()
            return
        }

        track = built
        sampleRate = rate
        channels = channelCount
        running = true
        synchronized(lock) {
            framesWritten = 0
            anchors.clear()
        }
    }

    private fun releaseTrack() {
        val target = track
        track = null
        sampleRate = 0
        channels = 0
        running = false
        synchronized(lock) {
            framesWritten = 0
            anchors.clear()
        }
        if (target != null) {
            try {
                target.pause()
                target.flush()
                target.stop()
            } catch (_: Throwable) {
            }
            try {
                target.release()
            } catch (_: Throwable) {
            }
        }
    }
}

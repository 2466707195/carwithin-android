package com.carwithin.receiver.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.carwithin.receiver.protocol.AnnexB
import com.carwithin.receiver.protocol.ParameterSets
import com.carwithin.receiver.protocol.VideoFormatInfo
import com.carwithin.receiver.protocol.VideoFrame
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * 视频解码：MediaCodec 异步模式 + Surface 直接输出。
 *
 * 关键是出帧时机 —— `releaseOutputBuffer(index, renderTimestampNanos)` 能让系统
 * 把这一帧压到指定时刻才提交给显示，这正是音画同步的落点：目标时刻由
 * [PlaybackClock] 按音频实际出声时间算出来。
 */
class VideoDecoder {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var clock: PlaybackClock? = null
    private var decoding = false

    private val thread = HandlerThread("cw-video").apply { start() }
    private val handler = Handler(thread.looper)

    private val pending = ArrayDeque<VideoFrame>()
    private val freeInputs = ArrayDeque<Int>()

    /** 关键帧前垫的参数集（Annex-B），用来救那些不完全认 csd 的解码器。 */
    private var inbandPrefix: ByteArray? = null

    @Volatile
    var lateFrames: Int = 0
        private set

    @Volatile
    var submittedFrames: Int = 0
        private set

    @Volatile
    var overflowDrops: Int = 0
        private set

    @Volatile
    var renderedFrames: Int = 0
        private set

    @Volatile
    var decoderName: String = ""
        private set

    var onFatalError: ((String) -> Unit)? = null

    /**
     * @param preferConfigRecord H.265 参数集用哪种形式塞 csd-0：
     *   false = Annex-B 裸 NAL（多数设备），true = 整条 hvcC 记录（少数设备）。
     *   H.264 不受这个开关影响，始终拆成 csd-0=SPS / csd-1=PPS。
     */
    fun configure(
        format: VideoFormatInfo,
        target: Surface,
        playbackClock: PlaybackClock,
        preferConfigRecord: Boolean = false
    ): Boolean {
        release()

        val mime = if (format.isHevc) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }
        val record = format.decoderRecord ?: return false

        val mediaFormat = MediaFormat.createVideoFormat(mime, format.width, format.height)
        mediaFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)

        if (format.isHevc) {
            val csd = if (preferConfigRecord) {
                ParameterSets.hevcRecord(record)
            } else {
                ParameterSets.hevcAnnexB(record)
            } ?: return false
            mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            inbandPrefix = ParameterSets.hevcAnnexB(record)
        } else {
            val sets = ParameterSets.h264(record) ?: return false
            mediaFormat.setByteBuffer("csd-0", ByteBuffer.wrap(sets.first))
            mediaFormat.setByteBuffer("csd-1", ByteBuffer.wrap(sets.second))
            inbandPrefix = sets.first + sets.second
        }

        return try {
            val decoder = MediaCodec.createDecoderByType(mime)
            decoder.setCallback(callback, handler)
            decoder.configure(mediaFormat, target, null, 0)
            synchronized(lock) {
                codec = decoder
                clock = playbackClock
                decoding = true
                decoderName = decoder.name
                renderedFrames = 0
                submittedFrames = 0
                lateFrames = 0
                overflowDrops = 0
                pending.clear()
                freeInputs.clear()
            }
            decoder.start()
            true
        } catch (t: Throwable) {
            release()
            onFatalError?.invoke(t.message ?: "解码器启动失败")
            false
        }
    }

    fun submit(frame: VideoFrame) {
        synchronized(lock) {
            if (!decoding) return
            val decoder = codec ?: return

            if (freeInputs.isEmpty()) {
                // 输入口全满：只保留最近几帧，宁可丢掉旧的也不要让延迟滚雪球。
                if (pending.size >= 6) pending.removeFirst()
                pending.addLast(frame)
                return
            }
            feed(decoder, freeInputs.removeFirst(), frame)
        }
    }

    fun requestKeyframeReset() {
        synchronized(lock) {
            pending.clear()
        }
    }

    fun release() {
        val decoder: MediaCodec?
        synchronized(lock) {
            decoding = false
            decoder = codec
            codec = null
            clock = null
            inbandPrefix = null
            pending.clear()
            freeInputs.clear()
        }
        if (decoder != null) {
            try {
                decoder.stop()
            } catch (_: Throwable) {
            }
            try {
                decoder.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun feed(decoder: MediaCodec, index: Int, frame: VideoFrame) {
        val buffer = try {
            decoder.getInputBuffer(index)
        } catch (t: Throwable) {
            null
        }
        if (buffer == null) {
            freeInputs.addLast(index)
            return
        }

        val size = AnnexB.lengthPrefixedToAnnexB(
            frame.sample,
            buffer,
            if (frame.keyframe) inbandPrefix else null
        )
        if (size <= 0) {
            overflowDrops++
            freeInputs.addLast(index)
            return
        }

        try {
            decoder.queueInputBuffer(index, 0, size, frame.timestampUs, 0)
            submittedFrames++
        } catch (t: Throwable) {
            freeInputs.addLast(index)
        }
    }

    private val callback = object : MediaCodec.Callback() {

        override fun onInputBufferAvailable(decoder: MediaCodec, index: Int) {
            synchronized(lock) {
                if (!decoding || codec !== decoder) {
                    freeInputs.addLast(index)
                    return
                }
                val frame = pending.pollFirst()
                if (frame == null) {
                    freeInputs.addLast(index)
                    return
                }
                feed(decoder, index, frame)
            }
        }

        override fun onOutputBufferAvailable(
            decoder: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo
        ) {
            try {
                if (info.size <= 0) {
                    decoder.releaseOutputBuffer(index, false)
                    return
                }
                renderedFrames++
                val playbackClock = clock
                if (playbackClock == null || !playbackClock.isReady) {
                    decoder.releaseOutputBuffer(index, true)
                    return
                }
                val target = playbackClock.localNanosFor(info.presentationTimeUs)
                val now = System.nanoTime()
                val delta = target - now
                if (delta < -150_000_000L) {
                    // 已经晚了 150ms 以上：再等只会越拖越远，直接显示。
                    lateFrames++
                    decoder.releaseOutputBuffer(index, true)
                } else {
                    decoder.releaseOutputBuffer(index, if (delta < 0L) now else target)
                }
            } catch (_: Throwable) {
            }
        }

        override fun onError(decoder: MediaCodec, e: MediaCodec.CodecException) {
            onFatalError?.invoke(e.diagnosticInfo ?: e.message ?: "解码器错误")
        }

        override fun onOutputFormatChanged(decoder: MediaCodec, format: MediaFormat) {
        }
    }
}

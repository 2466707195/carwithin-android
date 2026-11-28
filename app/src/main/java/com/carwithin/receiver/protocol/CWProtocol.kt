package com.carwithin.receiver.protocol

import java.nio.ByteBuffer

/**
 * CarWithin 输出协议（对应 App 内 BrowserReceiverPage 的网页接收端，1.0.5 源码）。
 *
 * 连接：ws://<iPhone IP>:9888/stream
 * 客户端：ready(decoder=webcodecs) → display → 收 format + 二进制帧
 * 二进制：1 字节 tag（0 依赖帧 / 1 关键帧 / 3 音频）+ 8 字节大端 µs + 数据
 *   视频数据是 4 字节长度前缀的 NAL（AVCC/HVCC）
 *   音频：[9..12] 采样率 BE、[13] 声道、[14] 流号、[15...] Int16 小端交错
 */
enum class PacketTag(val value: Int) {
    DELTA(0),
    KEYFRAME(1),
    INITIALIZATION(2),
    AUDIO(3),
    TIMED_DELTA(4),
    TIMED_KEYFRAME(5);

    companion object {
        fun of(tag: Int): PacketTag? = entries.firstOrNull { it.value == tag }
    }
}

data class VideoFormatInfo(
    val codec: String,
    val name: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val decoderRecord: ByteArray?
) {
    val isHevc: Boolean
        get() = codec.startsWith("hvc1") || codec.startsWith("hev1") || codec.startsWith("hvc")

    val summary: String
        get() = "$name · ${width}×$height · ${fps}fps"

    val aspect: Float
        get() = if (height > 0) width.toFloat() / height.toFloat() else 16f / 9f
}

class VideoFrame(
    val keyframe: Boolean,
    val timestampUs: Long,
    val sample: ByteArray
) {
    /**
     * 送给解码器的时间戳，含义是「我们希望这一帧在本地哪个时刻上屏（µs）」。
     *
     * 不能直接用 [timestampUs]：那是服务端收到这一帧的时刻，编码器一抖就会连着几帧
     * 同一个时间戳涌过来，按它排期就会一阵一阵地出画面（看起来就是掉帧）。
     * 由接收端自己按帧间隔重排，才能匀速播放。
     */
    var ptsUs: Long = timestampUs
}

class AudioPacket(
    val timestampUs: Long,
    val sampleRate: Int,
    val channels: Int,
    val stream: Int,
    val payload: ByteArray
)

data class TouchPoint(val id: Int, val x: Double, val y: Double)

object CWParser {

    fun video(data: ByteArray): VideoFrame? {
        if (data.size <= 9) return null
        val tag = data[0].toInt() and 0xFF
        if (tag != PacketTag.DELTA.value && tag != PacketTag.KEYFRAME.value) return null
        return VideoFrame(
            keyframe = tag == PacketTag.KEYFRAME.value,
            timestampUs = readUInt64(data, 1),
            sample = data.copyOfRange(9, data.size)
        )
    }

    fun audio(data: ByteArray): AudioPacket? {
        if (data.size <= 15) return null
        if ((data[0].toInt() and 0xFF) != PacketTag.AUDIO.value) return null
        val rate = ((data[9].toInt() and 0xFF) shl 24) or
                ((data[10].toInt() and 0xFF) shl 16) or
                ((data[11].toInt() and 0xFF) shl 8) or
                (data[12].toInt() and 0xFF)
        val channels = data[13].toInt() and 0xFF
        val stream = data[14].toInt() and 0xFF
        if (rate < 8_000 || rate > 48_000 || channels !in 1..2) return null
        val payload = data.copyOfRange(15, data.size)
        if (payload.size < 2 * channels) return null
        return AudioPacket(
            timestampUs = readUInt64(data, 1),
            sampleRate = rate,
            channels = channels,
            stream = stream,
            payload = payload
        )
    }

    private fun readUInt64(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            val position = offset + index
            if (position >= data.size) break
            value = (value shl 8) or (data[position].toLong() and 0xFF)
        }
        return value
    }
}

/**
 * 把 4 字节长度前缀的 NAL 转成 Annex-B（00 00 00 01），MediaCodec 只吃这种。
 * 返回写入字节数，0 表示这帧数据不完整/放不下。
 */
object AnnexB {

    /**
     * @param prefix 关键帧前垫进去的 Annex-B 参数集（VPS/SPS/PPS 或 SPS/PPS）。
     *   有些解码器不完全认 csd，把参数集随关键帧再送一次就能出图。
     */
    fun lengthPrefixedToAnnexB(
        source: ByteArray,
        destination: ByteBuffer,
        prefix: ByteArray? = null
    ): Int {
        destination.clear()
        val capacity = destination.capacity()
        var written = 0

        if (prefix != null && prefix.isNotEmpty()) {
            if (prefix.size > capacity) return 0
            destination.put(prefix)
            written = prefix.size
        }

        var offset = 0
        while (offset + 4 <= source.size) {
            val length = ((source[offset].toInt() and 0xFF) shl 24) or
                    ((source[offset + 1].toInt() and 0xFF) shl 16) or
                    ((source[offset + 2].toInt() and 0xFF) shl 8) or
                    (source[offset + 3].toInt() and 0xFF)
            if (length <= 0 || length > source.size - offset - 4) return 0
            if (written + 4 + length > capacity) return 0
            destination.put(0)
            destination.put(0)
            destination.put(0)
            destination.put(1)
            destination.put(source, offset + 4, length)
            written += 4 + length
            offset += 4 + length
        }
        return written
    }

    fun withStartCode(vararg units: ByteArray): ByteArray {
        val total = units.sumOf { it.size + 4 }
        val out = ByteArray(total)
        var cursor = 0
        for (unit in units) {
            out[cursor] = 0; out[cursor + 1] = 0; out[cursor + 2] = 0; out[cursor + 3] = 1
            cursor += 4
            System.arraycopy(unit, 0, out, cursor, unit.size)
            cursor += unit.size
        }
        return out
    }
}

/**
 * 从 avcC / hvcC 解码配置记录里取出参数集。
 *
 * H.264 交给 MediaCodec 的是 csd-0=SPS、csd-1=PPS（都带起始码）；
 * H.265 直接把整条 hvcC 塞进 csd-0（ExoPlayer 的做法，兼容性最好）。
 */
object ParameterSets {

    fun h264(record: ByteArray): Pair<ByteArray, ByteArray>? {
        if (record.size < 7 || record[0].toInt() != 1) return null
        var index = 5
        val spsCount = record[index].toInt() and 0x1F
        index += 1
        val sps = ArrayList<ByteArray>()
        repeat(spsCount) {
            val read = readUnit(record, index) ?: return null
            sps.add(read.first)
            index = read.second
        }
        if (index >= record.size) return null
        val ppsCount = record[index].toInt() and 0xFF
        index += 1
        val pps = ArrayList<ByteArray>()
        repeat(ppsCount) {
            val read = readUnit(record, index) ?: return null
            pps.add(read.first)
            index = read.second
        }
        if (sps.isEmpty() || pps.isEmpty()) return null
        return AnnexB.withStartCode(*sps.toTypedArray()) to AnnexB.withStartCode(*pps.toTypedArray())
    }

    fun hevcRecord(record: ByteArray): ByteArray? {
        if (record.size <= 23 || record[0].toInt() != 1) return null
        return record
    }

    /**
     * hvcC → Annex-B 形式的 VPS+SPS+PPS（按这个顺序，每个带起始码）。
     *
     * 有些设备的 H.265 解码器只认这种「裸 NAL + 起始码」的参数集，
     * 喂整条 hvcC 记录会 configure 成功但一帧都出不来 —— 所以两种都要能试。
     */
    fun hevcAnnexB(record: ByteArray): ByteArray? {
        if (record.size <= 23 || record[0].toInt() != 1) return null
        val arrayCount = record[22].toInt() and 0xFF
        var index = 23
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null

        for (array in 0 until arrayCount) {
            if (index + 3 > record.size) break
            val nalType = record[index].toInt() and 0x3F
            val count = ((record[index + 1].toInt() and 0xFF) shl 8) or (record[index + 2].toInt() and 0xFF)
            index += 3
            for (unit in 0 until count) {
                val read = readUnit(record, index) ?: break
                when (nalType) {
                    32 -> if (vps == null) vps = read.first
                    33 -> if (sps == null) sps = read.first
                    34 -> if (pps == null) pps = read.first
                }
                index = read.second
            }
        }

        val units = listOfNotNull(vps, sps, pps)
        if (units.isEmpty()) return null
        return AnnexB.withStartCode(*units.toTypedArray())
    }

    private fun readUnit(record: ByteArray, index: Int): Pair<ByteArray, Int>? {
        if (index + 2 > record.size) return null
        val length = ((record[index].toInt() and 0xFF) shl 8) or (record[index + 1].toInt() and 0xFF)
        val start = index + 2
        if (length <= 0 || start + length > record.size) return null
        return record.copyOfRange(start, start + length) to (start + length)
    }
}

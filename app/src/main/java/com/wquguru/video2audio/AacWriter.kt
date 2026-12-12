package com.wquguru.video2audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/**
 * 流式写 M4A（AAC 编码）：PCM → 系统硬件 AAC 编码器 → MediaMuxer 封装。
 *
 * 编码思路借鉴自 wquguru/cicada (Apache-2.0) 的 Recorder.kt，但关键差异：
 * - **保留原始采样率/声道**（Cicada 写死 16kHz/单声道——那是给语音识别听的，人耳损失大）
 * - **比特率 192 kbps**（Cicada 32 kbps），人耳接近无损
 *
 * 与 [WavWriter] 同接口（AudioSink），ExtractService 按格式参数二选一。
 */
class AacWriter(
    file: File,
    val sampleRate: Int,
    val channels: Int,
    val bitRate: Int = 192_000,
) : AudioSink {

    class EncodeError(message: String) : Exception(message)

    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val codec: MediaCodec
    private var track = -1
    private var muxerStarted = false
    private var closed = false
    private var totalFrames = 0L          // 每声道样本数，用于 PTS
    private var failed = false

    init {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    override fun write(pcm: ByteArray, offset: Int, len: Int) {
        check(!closed) { "AacWriter 已关闭" }
        if (failed) return
        try {
            var off = offset
            var remaining = len
            while (remaining > 0) {
                val idx = codec.dequeueInputBuffer(10_000)
                if (idx < 0) continue
                val buf = codec.getInputBuffer(idx) ?: continue
                buf.clear()
                val n = minOf(remaining, buf.remaining())
                buf.put(pcm, off, n)
                val ptsUs = totalFrames * 1_000_000L / sampleRate
                codec.queueInputBuffer(idx, 0, n, ptsUs, 0)
                off += n
                remaining -= n
                totalFrames += n / (2 * channels)   // 16bit/声道样本数
                drain(false)
            }
        } catch (e: Exception) {
            failed = true
            throw EncodeError("AAC 编码失败：${e.javaClass.simpleName}")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            // 喂 EOS → 排空全部编码输出
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
            muxer.release()
        }
    }

    private fun drain(untilEnd: Boolean) {
        val info = MediaCodec.BufferInfo()
        var idle = 0
        while (true) {
            if (untilEnd && idle > 300) break            // 兜底，防死等
            val outIdx = codec.dequeueOutputBuffer(info, if (untilEnd) 10_000 else 0)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                outIdx >= 0 -> {
                    idle = 0
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && track >= 0) {
                        muxer.writeSampleData(track, buf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEnd) return
                    idle++
                }
                else -> if (!untilEnd) return
            }
        }
    }
}

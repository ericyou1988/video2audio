package com.wquguru.video2audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * 音频轨提取核心。
 *
 * 思路借鉴自 wquguru/cicada (Apache-2.0) 的 FileSource.kt：
 * MediaExtractor 解封装找到 audio/ 轨，MediaCodec 硬件解码出 PCM。
 *
 * 关键差异（不能照搬 Cicada 的地方）：
 * 这里**不做**重采样、不做单声道下混、不做倍速节流——那是 Cicada 做语音识别才需要的。
 * 我们做的是"无损提取"，必须保留原始采样率 / 声道 / 位深。
 */
class AudioExtractor {

    /** 音频轨元信息（只读格式，不解码整个文件）。 */
    data class TrackInfo(
        val mime: String,
        val sampleRate: Int,
        val channels: Int,
        val durationMs: Long,
        val trackIndex: Int,
    )

    class ExtractionError(val message: String) : Exception(message)

    companion object {

        /**
         * 快速解析：只解封装，找出第一条音频轨的格式。
         * 用于 UI 显示"音频信息"卡片，不花多少时间。
         * 无音频轨返回 null。
         */
        fun inspect(context: Context, uri: Uri): TrackInfo? {
            val ex = MediaExtractor()
            return try {
                ex.setDataSource(context, uri, null)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (!mime.startsWith("audio/")) continue
                    TrackInfo(
                        mime = mime,
                        sampleRate = f.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 48000,
                        channels = f.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 2,
                        durationMs = f.getLongOrNull(MediaFormat.KEY_DURATION) ?: 0L,
                        trackIndex = i,
                    )
                }
                null
            } catch (_: Exception) {
                null
            } finally {
                ex.release()
            }
        }

        /**
         * 解码音频轨为 PCM，流式回调。
         *
         * @param onPcm 每解出一块 PCM 就回调（byte 数组只包含有效 PCM 部分）
         * @param onProgress 0.0 ~ 1.0
         * @param isCancelled 返回 true 时中止
         * @return 实际写出的 PCM 字节数
         */
        fun decode(
            context: Context,
            uri: Uri,
            onPcm: (ByteArray, Int, Int) -> Unit,
            onProgress: (Double) -> Unit = {},
            isCancelled: () -> Boolean = { false },
        ): Int {
            val ex = MediaExtractor()
            val codec: MediaCodec? = try {
                ex.setDataSource(context, uri, null)
                val track = findAudioTrack(ex) ?: throw ExtractionError("这个视频没有音频轨")
                ex.selectTrack(track)
                val format = ex.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME)
                    ?: throw ExtractionError("无法识别音频编码")
                val c = MediaCodec.createDecoderByType(mime)
                c.configure(format, null, null, 0)
                c.start()

                val totalMs = format.getLongOrNull(MediaFormat.KEY_DURATION) ?: 0L
                var decoded = 0L

                // 输入侧
                var inputDone = false
                val info = MediaCodec.BufferInfo()
                while (true) {
                    if (isCancelled()) break
                    // 喂输入
                    if (!inputDone) {
                        val idx = c.dequeueInputBuffer(10_000)
                        if (idx >= 0) {
                            val buf = c.getInputBuffer(idx) ?: run { c.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); continue }
                            buf.clear()
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) {
                                c.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                c.queueInputBuffer(idx, 0, n, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                    // 取输出
                    val outIdx = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                        outIdx < 0 -> continue
                        else -> {
                            val buf = c.getOutputBuffer(outIdx) ?: run {
                                c.releaseOutputBuffer(outIdx, false)
                                continue
                            }
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val slice = ByteArray(info.size)
                            buf.get(slice)
                            decoded += info.size
                            onPcm(slice, 0, info.size)
                            if (totalMs > 0) {
                                onProgress(minOf(0.999, decoded.toDouble() /
                                    ((format.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 48000)
                                        * (format.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 2)
                                        * 2L * totalMs / 1000)))
                            }
                            c.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        }
                    }
                }
                onProgress(1.0)
                decoded.toInt().coerceAtMost(Int.MAX_VALUE)
            } catch (e: ExtractionError) {
                throw e
            } catch (e: Exception) {
                throw ExtractionError("解码失败（可能加密或格式不支持）：${e.javaClass.simpleName}")
            } finally {
                try { codec?.stop() } catch (_: Exception) {}
                codec?.release()
                ex.release()
            }
        }

        private fun findAudioTrack(ex: MediaExtractor): Int? {
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) return i
            }
            return null
        }

        private fun MediaFormat.getIntegerOrNull(key: String): Int? =
            if (containsKey(key)) getInteger(key) else null

        private fun MediaFormat.getLongOrNull(key: String): Long? =
            if (containsKey(key)) getLong(key) else null
    }
}

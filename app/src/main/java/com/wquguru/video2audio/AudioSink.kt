package com.wquguru.video2audio

/**
 * 导出目标：接收 PCM 流，写为最终音频文件。
 * 由 [WavWriter]（无损）和 [AacWriter]（压缩 M4A）实现。
 */
interface AudioSink {
    fun write(pcm: ByteArray, offset: Int = 0, len: Int = pcm.size)
    fun close()
}

package com.wquguru.video2audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.ByteBuffer

/**
 * 流式写 WAV：边写边追加 PCM，close() 时回填 RIFF/data 大小。
 *
 * 用 RandomAccessFile（随机访问）而不是 OutputStream，因为：
 * 目标保存位置走 SAF（ContentResolver 给的是不可 seek 的流），
 * 所以解码先写本地临时文件，回填完头再复制过去。
 *
 * WAV 头 44 字节：RIFF + fmt + data，PCM 未压缩（format tag = 1）。
 */
class WavWriter(file: File, val sampleRate: Int, val channels: Int, val bitsPerSample: Int = 16) : AudioSink {

    private val raf = RandomAccessFile(file, "rw")
    private var pcmBytes: Long = 0
    private var closed = false

    init {
        val blocksPerSecond = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()).putInt(36 + 0)          // RIFF size 稍后回填
        head.put("WAVE".toByteArray())
        head.put("fmt ".toByteArray()).putInt(16)               // fmt chunk 固定 16
        head.putShort(1.toShort())                              // PCM
        head.putShort(channels.toShort())
        head.putInt(sampleRate)
        head.putInt(blocksPerSecond)
        head.putShort(blockAlign.toShort())
        head.putShort(bitsPerSample.toShort())
        head.put("data".toByteArray()).putInt(0)                // data size 稍后回填
        raf.seek(0)
        raf.write(head.array())
    }

    override fun write(pcm: ByteArray, offset: Int, len: Int) {
        check(!closed) { "WavWriter 已关闭" }
        raf.write(pcm, offset, len)
        pcmBytes += len
    }

    fun writtenBytes(): Long = pcmBytes

    override fun close() {
        if (closed) return
        closed = true
        try {
            // 回填 RIFF size = 36 + pcmBytes；data size = pcmBytes
            val riffSize = (36 + pcmBytes).toInt()
            val dataSize = pcmBytes.toInt()
            raf.seek(4); raf.writeInt(riffSize)
            raf.seek(40); raf.writeInt(dataSize)
        } finally {
            raf.close()
        }
    }
}

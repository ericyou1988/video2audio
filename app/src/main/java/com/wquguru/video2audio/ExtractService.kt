package com.wquguru.video2audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File

/**
 * 前台导出服务：解码音频轨 → 临时 WAV（流式写）→ 复制到 SAF 目标 → 删临时。
 * 切后台 / 旋转屏幕不中断；通知栏展示进度 + 取消。
 *
 * 进度/结果通过 [Listener] 静态回调（主线程 post）交给 UI，**不用广播**——
 * 隐式广播在部分 Android 14/15 ROM 上收不到，曾导致 UI 卡 0%、取消无反应。
 *
 * 流程：
 *   1. inspect() 从容器格式读出真实采样率/声道（不解码）
 *   2. WavWriter 用真实格式写临时 .wav
 *   3. AudioExtractor.decode() 流式解 PCM 进 WavWriter（上报 已解码/总字节）
 *   4. 回填 WAV 头 → 流式复制到用户选的保存位置 → 删除临时文件
 */
class ExtractService : Service() {

    /** 主线程回调：total<=0 表示总量未知，UI 用不定进度。 */
    interface Listener {
        fun onProgress(decoded: Long, total: Long, pct: Int)
        fun onDone()
        fun onError(msg: String)
    }

    companion object {
        const val ACTION_START = "com.wquguru.video2audio.action.START"
        const val ACTION_CANCEL = "com.wquguru.video2audio.action.CANCEL"
        const val EXTRA_SRC = "src"
        const val EXTRA_DST = "dst"
        const val EXTRA_FORMAT = "format"
        const val FORMAT_WAV = "wav"
        const val FORMAT_M4A = "m4a"

        const val CHANNEL_ID = "extract"
        const val NOTIF_ID = 1

        @Volatile
        var listener: Listener? = null

        @Volatile
        var cancelled = false
            private set

        private val main = Handler(Looper.getMainLooper())

        fun requestCancel() { cancelled = true }

        private fun post(block: () -> Unit) = main.post { listener?.let { block() } }
    }

    private var srcUri: Uri? = null
    private var dstUri: Uri? = null
    private var format = FORMAT_WAV

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled = true
                return START_NOT_STICKY
            }
            ACTION_START -> {
                cancelled = false
                srcUri = intent.getParcelableExtra(EXTRA_SRC)
                dstUri = intent.getParcelableExtra(EXTRA_DST)
                format = intent.getStringExtra(EXTRA_FORMAT) ?: FORMAT_WAV
                if (srcUri == null || dstUri == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startAsForeground("准备导出…", -1)
                Thread({ run() }, "Video2AudioExtract").start()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 服务退出时不主动清 listener，交给 Activity 自己管理；避免 Activity 重建后收不到
        super.onDestroy()
    }

    private fun run() {
        val src = srcUri ?: return
        val dst = dstUri ?: return
        val temp = File(cacheDir, if (format == FORMAT_M4A) "extract.part.m4a" else "extract.part.wav")
        var writer: AudioSink? = null
        try {
            if (temp.exists()) temp.delete()

            // 1. 从容器读真实音频格式
            val info = AudioExtractor.inspect(this, src)
                ?: throw AudioExtractor.ExtractionError("这个视频没有音频轨")

            // 2. 按格式选写出目标：无损 WAV 或 压缩 M4A（保留原始采样率/声道）
            writer = if (format == FORMAT_M4A)
                AacWriter(temp, info.sampleRate, info.channels)
            else
                WavWriter(temp, info.sampleRate, info.channels, 16)

            // 3. 解码 PCM → WAV
            AudioExtractor.decode(
                this, src,
                onPcm = { buf, off, len -> writer.write(buf, off, len) },
                onProgress = { decoded, total ->
                    val pct = if (total > 0) (decoded * 100 / total).toInt().coerceIn(0, 100) else -1
                    notifyProgress(pct)
                    val d = decoded; val t = total; val p = pct
                    post { listener?.onProgress(d, t, p) }
                },
                isCancelled = { cancelled },
            )
            writer.close()

            if (cancelled) {
                cleanup(temp)
                post { listener?.onError("已取消") }
                return
            }

            // 4. 复制到 SAF 目标（流式，不整读进内存）
            notifyProgress(100)
            contentResolver.openOutputStream(dst)?.use { out ->
                temp.inputStream().use { input -> input.copyTo(out) }
            } ?: throw AudioExtractor.ExtractionError("无法写入目标位置")

            cleanup(temp)
            post { listener?.onDone() }
        } catch (e: AudioExtractor.ExtractionError) {
            post { listener?.onError(e.message ?: "导出失败") }
        } catch (e: Exception) {
            post { listener?.onError("导出失败：${e.message ?: e.javaClass.simpleName}") }
        } finally {
            try { writer?.close() } catch (_: Exception) {}
            cleanup(temp)
            stopSelf()
        }
    }

    private fun cleanup(f: File) {
        try { if (f.exists()) f.delete() } catch (_: Exception) {}
    }

    private fun startAsForeground(text: String, progress: Int) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "导出", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        val cancelPi = PendingIntent.getService(
            this, 0, Intent(this, ExtractService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("视频提取音频")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(100, progress.coerceAtLeast(0), progress < 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPi)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun notifyProgress(pct: Int) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val text = if (pct >= 0) "正在导出… $pct%" else "正在导出…"
        nm.notify(NOTIF_ID, Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("视频提取音频")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .build())
    }
}

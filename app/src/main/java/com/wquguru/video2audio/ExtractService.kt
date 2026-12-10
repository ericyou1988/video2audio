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
import android.os.IBinder
import java.io.File

/**
 * 前台导出服务：解码音频轨 → 临时 WAV（流式写）→ 复制到 SAF 目标 → 删临时。
 * 切后台 / 旋转屏幕不中断；通知栏展示进度 + 取消。
 *
 * 流程：
 *   1. inspect() 从容器格式读出真实采样率/声道（不解码）
 *   2. WavWriter 用真实格式写临时 .wav
 *   3. AudioExtractor.decode() 流式解 PCM 进 WavWriter
 *   4. 回填 WAV 头 → 流式复制到用户选的保存位置 → 删除临时文件
 */
class ExtractService : Service() {

    companion object {
        const val ACTION_START = "com.wquguru.video2audio.action.START"
        const val ACTION_CANCEL = "com.wquguru.video2audio.action.CANCEL"
        const val EXTRA_SRC = "src"
        const val EXTRA_DST = "dst"

        const val BROADCAST = "com.wquguru.video2audio.PROGRESS"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_DONE = "done"
        const val EXTRA_ERROR = "error"

        const val CHANNEL_ID = "extract"
        const val NOTIF_ID = 1

        @Volatile
        var cancelled = false
            private set

        fun requestCancel() { cancelled = true }
    }

    private var srcUri: Uri? = null
    private var dstUri: Uri? = null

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
                if (srcUri == null || dstUri == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startAsForeground("准备导出…", 0)
                Thread({ run() }, "Video2AudioExtract").start()
            }
        }
        return START_NOT_STICKY
    }

    private fun run() {
        val src = srcUri ?: return
        val dst = dstUri ?: return
        val temp = File(cacheDir, "extract.part.wav")
        var writer: WavWriter? = null
        try {
            if (temp.exists()) temp.delete()

            // 1. 从容器读真实音频格式
            val info = AudioExtractor.inspect(this, src)
                ?: throw AudioExtractor.ExtractionError("这个视频没有音频轨")

            // 2. 流式写临时 WAV（真实采样率/声道，16bit PCM）
            writer = WavWriter(temp, info.sampleRate, info.channels, 16)

            // 3. 解码 PCM → WAV
            AudioExtractor.decode(
                this, src,
                onPcm = { buf, off, len -> writer.write(buf, off, len) },
                onProgress = { p ->
                    val pct = (p * 100).toInt().coerceIn(0, 100)
                    notifyProgress(pct)
                    broadcastProgress(pct)
                },
                isCancelled = { cancelled },
            )
            writer.close()

            if (cancelled) { cleanup(temp); stopSelf(); return }

            // 4. 复制到 SAF 目标（流式，不整读进内存）
            notifyProgress(100)
            contentResolver.openOutputStream(dst)?.use { out ->
                temp.inputStream().use { input -> input.copyTo(out) }
            } ?: throw AudioExtractor.ExtractionError("无法写入目标位置")

            cleanup(temp)
            sendBroadcast(Intent(BROADCAST).putExtra(EXTRA_DONE, true))
        } catch (e: AudioExtractor.ExtractionError) {
            broadcastError(e.message ?: "导出失败")
        } catch (e: Exception) {
            broadcastError("导出失败：${e.message ?: e.javaClass.simpleName}")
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
            .setProgress(100, progress, progress == 0)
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
        nm.notify(NOTIF_ID, Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("视频提取音频")
            .setContentText("正在导出… $pct%")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setProgress(100, pct, false)
            .build())
    }

    private fun broadcastProgress(pct: Int) {
        sendBroadcast(Intent(BROADCAST).putExtra(EXTRA_PROGRESS, pct))
    }

    private fun broadcastError(message: String) {
        sendBroadcast(Intent(BROADCAST).putExtra(EXTRA_ERROR, message))
    }
}

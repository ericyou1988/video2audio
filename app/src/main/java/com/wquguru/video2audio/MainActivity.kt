package com.wquguru.video2audio

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 单 Activity 状态机：Empty → Picked → Exporting → Done / Error
 * 纯框架实现，无第三方依赖。
 */
class MainActivity : Activity() {

    private enum class State { EMPTY, PICKED, EXPORTING, DONE, ERROR }

    companion object {
        private const val REQ_PICK = 1001
        private const val REQ_SAVE = 1002
    }

    private lateinit var content: LinearLayout
    private var state = State.EMPTY
    private var pendingSrc: Uri? = null
    private var pendingInfo: AudioExtractor.TrackInfo? = null
    private var lastOutput: Uri? = null
    private var errorMessage = ""
    private var progress = 0
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action != ExtractService.BROADCAST) return
            when {
                i.hasExtra(ExtractService.EXTRA_DONE) -> {
                    state = State.DONE; progress = 100; render()
                }
                i.hasExtra(ExtractService.EXTRA_ERROR) -> {
                    errorMessage = i.getStringExtra(ExtractService.EXTRA_ERROR) ?: "导出失败"
                    state = State.ERROR; render()
                }
                i.hasExtra(ExtractService.EXTRA_PROGRESS) -> {
                    progress = i.getIntExtra(ExtractService.EXTRA_PROGRESS, 0)
                    progressBar?.progress = progress
                    progressText?.text = "$progress%"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        render()
    }

    override fun onResume() {
        super.onResume()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            registerReceiver(receiver, IntentFilter(ExtractService.BROADCAST), Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, IntentFilter(ExtractService.BROADCAST))
        }
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    // ── 渲染 ─────────────────────────────────────────────────────────

    private fun render() {
        content.removeAllViews()
        title("视频提取音频")

        when (state) {
            State.EMPTY -> {
                subtitle("选一个手机里的视频，把它最原始的音频导出成 WAV。\n不压缩、不转码、不上传。")
                primaryButton("选择视频", ::pickVideo)
            }

            State.PICKED -> {
                val info = pendingInfo
                if (pendingSrc == null || info == null) { state = State.EMPTY; return render() }
                fileCard(pendingSrc!!, info)
                primaryButton("导出音频", ::pickSaveLocation)
                secondaryButton("重新选择", ::pickVideo)
            }

            State.EXPORTING -> {
                progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100; progress = 0
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap())
                }
                content.addView(progressBar, top(16))
                progressText = text("$progress%", dp(14))
                content.addView(progressText, top(8))
                content.addView(text("音频解码本身就比实时快很多，30 分钟视频通常几十秒到一分钟左右。", dp(12), gray()), top(8))
                secondaryButton("取消", ::cancelExtraction)
            }

            State.DONE -> {
                content.addView(text("✓ 导出完成", dp(18)), top(8))
                content.addView(text("文件已保存到你在上一步选择的位置。", dp(13), gray()), top(8))
                val dst = lastOutput
                if (dst != null) {
                    primaryButton("打开音频", { openFile(dst) })
                    secondaryButton("分享", { shareFile(dst) })
                }
                secondaryButton("再导出一个", ::pickVideo)
            }

            State.ERROR -> {
                content.addView(text(errorMessage, dp(14)), top(8))
                secondaryButton("重新选择", ::pickVideo)
            }
        }
    }

    private fun fileCard(uri: Uri, info: AudioExtractor.TrackInfo) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded()
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        content.addView(card, top(4))
        card.addView(text(fileName(uri), dp(14)))
        card.addView(text("时长：${formatDuration(info.durationMs)}", dp(13), gray()), top(6))
        card.addView(text("音频：${info.mime} · ${info.sampleRate / 1000.0} kHz · ${channelsName(info.channels)} · 16bit", dp(13), gray()), top(2))
        card.addView(text("预估导出：≈ ${formatSize(estimatedBytes(info))}", dp(13), gray()), top(2))
    }

    // ── 交互 ─────────────────────────────────────────────────────────

    private fun pickVideo() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); setDataAndType("*/*", "video/*") }
        startActivityForResult(i, REQ_PICK)
    }

    private fun pickSaveLocation() {
        val info = pendingInfo ?: return
        val src = pendingSrc ?: return
        val base = fileName(src).substringBeforeLast('.')
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            setDataAndType("*/*", "audio/x-wav")
            putExtra(Intent.EXTRA_TITLE, "$base.wav")
        }
        startActivityForResult(i, REQ_SAVE)
    }

    private fun startExtraction(dst: Uri) {
        val src = pendingSrc ?: return
        state = State.EXPORTING
        render()
        val i = Intent(this, ExtractService::class.java).apply {
            action = ExtractService.ACTION_START
            putExtra(ExtractService.EXTRA_SRC, src)
            putExtra(ExtractService.EXTRA_DST, dst)
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun cancelExtraction() {
        ExtractService.requestCancel()
        sendBroadcast(Intent(this, ExtractService::class.java).setAction(ExtractService.ACTION_CANCEL))
    }

    private fun openFile(uri: Uri) {
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "audio/x-wav")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun shareFile(uri: Uri) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "audio/x-wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "分享音频"))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_PICK -> {
                val uri = data.data ?: return
                pendingSrc = uri
                val info = AudioExtractor.inspect(this, uri)
                if (info == null) { errorMessage = "这个文件里没有音频轨"; state = State.ERROR; render(); return }
                pendingInfo = info
                state = State.PICKED
                render()
            }
            REQ_SAVE -> {
                val dst = data.data ?: return
                startExtraction(dst)
                lastOutput = dst
            }
        }
    }

    // ── 小工具 ───────────────────────────────────────────────────────

    private fun estimatedBytes(info: AudioExtractor.TrackInfo): Long =
        info.durationMs / 1000 * info.sampleRate * info.channels * 2

    private fun fileName(uri: Uri): String {
        var name = "video"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c: Cursor ->
                if (c.moveToFirst()) name = c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: name
    }

    private fun channelsName(n: Int) = when (n) {
        1 -> "单声道"
        2 -> "立体声"
        else -> "$n 声道"
    }

    private fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return if (s < 3600) String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        else String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) String.format(Locale.US, "%.2f GB", mb / 1024) else String.format(Locale.US, "%.0f MB", mb)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun wrap() = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun gray() = 0xFF888888.toInt()

    private fun title(s: String) {
        val v = TextView(this).apply { text = s; textSize = 22f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        content.addView(v, top(4))
    }

    private fun subtitle(s: String) {
        val v = TextView(this).apply { text = s; textSize = 14f; setLineSpacing(0f, 1.35f); setTextColor(0xFF555555.toInt()) }
        content.addView(v, top(10))
    }

    private fun text(s: String, size: Int, color: Int = 0xFF222222.toInt()): TextView =
        TextView(this).apply { text = s; textSize = size.toFloat(); setTextColor(color) }

    private fun top(marginDp: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap()).apply {
        topMargin = dp(marginDp)
    }

    private fun primaryButton(label: String, onClick: () -> Unit) {
        val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; textSize = 15f; isAllCaps = false; setTextColor(0xFFFFFFFF.toInt()); setOnClickListener { onClick() }
            background = rounded(0xFF1A73E8.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        content.addView(b, top(20))
    }

    private fun secondaryButton(label: String, onClick: () -> Unit) {
        val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; textSize = 15f; isAllCaps = false; setTextColor(0xFF1A73E8.toInt()); setOnClickListener { onClick() }
        }
        content.addView(b, top(6))
    }

    private fun rounded(color: Int = 0xFFFFFFFF.toInt()): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(10).toFloat()
        }
}

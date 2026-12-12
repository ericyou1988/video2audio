package com.wquguru.video2audio

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.database.Cursor
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * 单 Activity 状态机：Empty → Picked → Exporting → Done / Error
 * 纯框架实现，无第三方依赖。
 *
 * 进度/结果来自 ExtractService.Listener（主线程回调），不用广播——
 * 隐式广播在部分 Android 14/15 ROM 收不到，曾导致 UI 卡 0%、取消无反应。
 *
 * UI 风格：Notion（极简、黑白灰、留白、圆角卡片、深色主按钮）。
 */
class MainActivity : Activity() {

    private enum class State { EMPTY, PICKED, EXPORTING, DONE, ERROR }

    companion object {
        private const val REQ_PICK = 1001
        private const val REQ_SAVE = 1002

        // ── Notion 调色板 ─────────────────────────────────────────
        private const val INK = 0xFF37352F.toInt()      // 主文字（Notion 墨色）
        private const val SUB = 0xFF787774.toInt()      // 次文字（Notion 灰）
        private const val FAINT = 0xFF9B9A97.toInt()    // 辅助（浅灰）
        private const val CARD = 0xFFF7F6F3.toInt()     // 卡片底（Notion 灰白）
        private const val CTA = 0xFF191919.toInt()      // 主按钮（Notion 深色）
        private const val WHITE = 0xFFFFFFFF.toInt()
    }

    private lateinit var content: LinearLayout
    private var state = State.EMPTY
    private var pendingSrc: Uri? = null
    private var pendingInfo: AudioExtractor.TrackInfo? = null
    private var lastOutput: Uri? = null
    private var format = ExtractService.FORMAT_WAV      // 当前选中的导出格式（WAV 无损 / M4A 压缩）
    private var lastFormat = ExtractService.FORMAT_WAV // 上次导出的格式（决定打开/分享的 MIME）
    private var errorMessage = ""
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null

    private val timeoutHandler = Handler(Looper.getMainLooper())
    private val timeoutRunnable = Runnable {
        if (state == State.EXPORTING) {
            errorMessage = "导出无响应（可能后台服务被系统限制），请重新选择视频再试。"
            state = State.ERROR
            render()
        }
    }
    private var lastProgressAt = 0L

    /** 服务端回调：只在 EXPORTING 状态响应，避免过期回调污染。 */
    private val extractListener = object : ExtractService.Listener {
        override fun onProgress(decoded: Long, total: Long, pct: Int) {
            if (state != State.EXPORTING) return
            timeoutHandler.removeCallbacks(timeoutRunnable)
            val now = System.currentTimeMillis()
            if (now - lastProgressAt < 300) return   // 节流：每 300ms 最多刷一次
            lastProgressAt = now
            if (pct >= 0) {
                progressBar?.isIndeterminate = false
                progressBar?.progress = pct
                progressText?.text = "$pct%"
            } else {
                progressBar?.isIndeterminate = true
                progressText?.text = "已解码 ${formatSize(decoded)}"
            }
        }

        override fun onDone() {
            if (state != State.EXPORTING) return
            timeoutHandler.removeCallbacks(timeoutRunnable)
            state = State.DONE
            render()
        }

        override fun onError(msg: String) {
            if (state != State.EXPORTING) return
            timeoutHandler.removeCallbacks(timeoutRunnable)
            if (msg == "已取消") {
                state = State.EMPTY
                pendingSrc = null
                pendingInfo = null
                render()
            } else {
                errorMessage = msg
                state = State.ERROR
                render()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(32))
        }
        setContentView(ScrollView(this).apply { addView(content) })
        render()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (ExtractService.listener === extractListener) ExtractService.listener = null
    }

    // ── 渲染 ─────────────────────────────────────────────────────────

    private fun render() {
        content.removeAllViews()
        brand()   // Notion 风：波形 logo + 标题

        when (state) {
            State.EMPTY -> {
                subtitle("选一个手机里的视频，把它的原始音频导出成文件。\n无损 WAV 或压缩 M4A 都行，全程本地、不上传。")
                primaryButton("选择视频", ::pickVideo)
            }

            State.PICKED -> {
                val info = pendingInfo
                if (pendingSrc == null || info == null) { state = State.EMPTY; return render() }
                fileCard(pendingSrc!!, info)
                formatPicker()
                primaryButton("导出音频", ::pickSaveLocation)
                secondaryButton("重新选择", ::pickVideo)
            }

            State.EXPORTING -> {
                progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100; progress = 0
                    progressTintList = ColorStateList.valueOf(INK)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap())
                }
                content.addView(progressBar, top(20))
                progressText = text("正在准备…", 14, SUB)
                content.addView(progressText, top(6))
                content.addView(text("音频解码本身就比实时快很多，30 分钟视频通常几十秒到一分钟左右。", 12, FAINT), top(10))
                secondaryButton("取消", ::cancelExtraction)
            }

            State.DONE -> {
                content.addView(text("导出完成", 18, INK, bold = true), top(8))
                content.addView(text("文件已保存到你在上一步选择的位置。", 13, SUB), top(8))
                val dst = lastOutput
                if (dst != null) {
                    primaryButton("打开音频", { openFile(dst) })
                    secondaryButton("分享", { shareFile(dst) })
                }
                secondaryButton("再导出一个", ::pickVideo)
            }

            State.ERROR -> {
                content.addView(text(errorMessage, 14, SUB), top(8))
                secondaryButton("重新选择", ::pickVideo)
            }
        }
    }

    /** 顶部品牌区：小波形 logo + 标题（Notion 风）。 */
    private fun brand() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        row.addView(logo)
        val t = TextView(this).apply {
            text = "视频提取音频"; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(INK)
        }
        row.addView(t, LinearLayout.LayoutParams(0, wrap()).apply { weight = 1f; marginStart = dp(12) })
        content.addView(row)
    }

    private fun fileCard(uri: Uri, info: AudioExtractor.TrackInfo) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 14)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        content.addView(card, top(20))
        card.addView(text(fileName(uri), 15, INK, bold = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END   // 长文件名省略，防溢出
        })
        card.addView(text("时长 ${formatDuration(info.durationMs)} · ${String.format(Locale.US, "%.1f", info.sampleRate / 1000.0)} kHz · ${channelsName(info.channels)}", 13, SUB), top(8))
        val est = if (format == ExtractService.FORMAT_M4A) estimatedM4aBytes(info) else estimatedBytes(info)
        card.addView(text("${mimeShort(info.mime)} · 16bit · 预估 ${formatSize(est)}", 13, SUB), top(4))
    }

    /** 格式选择：两个 segment 按钮（Notion 风），选中深色。 */
    private fun formatPicker() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        content.addView(row, top(16))
        val items = listOf("无损 WAV" to ExtractService.FORMAT_WAV, "压缩 M4A" to ExtractService.FORMAT_M4A)
        items.forEachIndexed { i, (label, fmt) ->
            val selected = format == fmt
            val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = label; textSize = 14f; isAllCaps = false
                setTextColor(if (selected) WHITE else INK)
                background = rounded(if (selected) CTA else CARD, 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { if (format != fmt) { format = fmt; render() } }
            }
            row.addView(b, LinearLayout.LayoutParams(0, wrap()).apply {
                weight = 1f; marginEnd = if (i == items.lastIndex) 0 else dp(8)
            })
        }
    }

    /** M4A 预估：192 kbps AAC。 */
    private fun estimatedM4aBytes(info: AudioExtractor.TrackInfo): Long =
        info.durationMs / 1000 * 192_000L / 8

    /** mime → 友好短名（避免 audio/mp4a-latm 这类长串挤乱卡片）。 */
    private fun mimeShort(mime: String): String = when {
        mime.contains("mp4a") || mime.contains("aac") -> "AAC"
        mime.contains("opus") -> "Opus"
        mime.contains("vorbis") -> "Vorbis"
        mime.contains("flac") -> "FLAC"
        mime.contains("wav") || mime.contains("pcm") -> "WAV"
        mime.contains("mp4") -> "MP4"
        else -> mime.substringAfterLast('/').uppercase()
    }

    // ── 交互 ─────────────────────────────────────────────────────────

    private fun pickVideo() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); setType("video/*") }
        startActivityForResult(i, REQ_PICK)
    }

    private fun pickSaveLocation() {
        val src = pendingSrc ?: return
        val base = fileName(src).substringBeforeLast('.')
        val isM4a = format == ExtractService.FORMAT_M4A
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            setType(if (isM4a) "audio/mp4" else "audio/x-wav")
            putExtra(Intent.EXTRA_TITLE, if (isM4a) "$base.m4a" else "$base.wav")
        }
        startActivityForResult(i, REQ_SAVE)
    }

    private fun startExtraction(dst: Uri) {
        val src = pendingSrc ?: return
        lastFormat = format
        state = State.EXPORTING
        progressBar = null
        progressText = null
        render()
        ExtractService.listener = extractListener
        lastProgressAt = 0L
        timeoutHandler.removeCallbacks(timeoutRunnable)
        timeoutHandler.postDelayed(timeoutRunnable, 90_000)
        val i = Intent(this, ExtractService::class.java).apply {
            action = ExtractService.ACTION_START
            putExtra(ExtractService.EXTRA_SRC, src)
            putExtra(ExtractService.EXTRA_DST, dst)
            putExtra(ExtractService.EXTRA_FORMAT, format)
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun cancelExtraction() {
        timeoutHandler.removeCallbacks(timeoutRunnable)
        ExtractService.requestCancel()
    }

    private fun openFile(uri: Uri) {
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, outMime())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }

    private fun shareFile(uri: Uri) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = outMime()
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

    /** 上次导出格式的 MIME（打开/分享用）。 */
    private fun outMime(): String =
        if (lastFormat == ExtractService.FORMAT_M4A) "audio/mp4" else "audio/x-wav"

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

    private fun subtitle(s: String) {
        val v = TextView(this).apply { text = s; textSize = 14f; setLineSpacing(0f, 1.4f); setTextColor(SUB) }
        content.addView(v, top(16))
    }

    private fun text(s: String, size: Int, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply { text = s; textSize = size.toFloat(); setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD) }

    private fun top(marginDp: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap()).apply {
        topMargin = dp(marginDp)
    }

    /** Notion 主按钮：深色底 + 白字，圆角，高对比。 */
    private fun primaryButton(label: String, onClick: () -> Unit) {
        val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; textSize = 15f; isAllCaps = false; setTextColor(WHITE); setOnClickListener { onClick() }
            background = rounded(CTA, 10)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        content.addView(b, top(24))
    }

    /** Notion 次按钮：浅灰底 + 墨色字，圆角。 */
    private fun secondaryButton(label: String, onClick: () -> Unit) {
        val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; textSize = 15f; isAllCaps = false; setTextColor(INK); setOnClickListener { onClick() }
            background = rounded(CARD, 10)
            setPadding(dp(16), dp(13), dp(16), dp(13))
        }
        content.addView(b, top(10))
    }

    private fun rounded(color: Int, radiusDp: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }
}

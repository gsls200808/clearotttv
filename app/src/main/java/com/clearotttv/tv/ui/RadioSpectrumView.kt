package com.clearotttv.tv.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 纯音频广播频道的实时频谱柱状图。
 * 仅使用 API 18 可用接口，standard 与 lite 共用；通过 Visualizer 采集当前播放会话的 FFT。
 */
class RadioSpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onPermissionNeeded: ((Activity) -> Unit)? = null

    private val barCount = 32
    private val levels = FloatArray(barCount)
    private val peaks = FloatArray(barCount)
    private val handler = Handler(Looper.getMainLooper())
    private val invalidateRunnable = Runnable { invalidate() }

    private var visualizer: Visualizer? = null
    private var activeSession = Int.MIN_VALUE
    private var lastSessionId = 0
    private var host: Activity? = null
    private var wanted = false
    private var permissionPrompted = false
    private var statusMessage = ""

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0FFFFFF.toInt() }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3E5E7EB.toInt()
        textSize = 14f * context.resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99CBD5E1.toInt()
        textSize = 13f * context.resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }
    private val listener = object : Visualizer.OnDataCaptureListener {
        override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit

        override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
            if (fft == null || fft.size < 4) return
            val bins = fft.size / 2
            val half = fft.size / 2
            for (i in 0 until barCount) {
                val from = binRange(i, bins)
                val to = max(from + 1, binRange(i + 1, bins))
                var sum = 0f
                var count = 0
                for (b in from until minOf(to, bins)) {
                    val real = fft[b].toFloat()
                    val imag = fft[half + b].toFloat()
                    val mag = sqrt(real * real + imag * imag)
                    sum += mag
                    count++
                }
                val avg = if (count > 0) sum / count else 0f
                // 频谱幅度按对数压缩，避免能量集中在低频时高频柱几乎不动
                val normalized = (log10(1f + avg) / log10(1f + 128f * sqrt(2f))).coerceIn(0f, 1f)
                levels[i] = max(levels[i] * 0.55f, normalized)
                peaks[i] = max(levels[i], peaks[i] - 0.018f)
            }
            handler.post(invalidateRunnable)
        }
    }

    /** 由 Activity 在播放状态变化时调用；enabled 为「广播频道且无视频流」 */
    fun update(activity: Activity, sessionId: Int, enabled: Boolean) {
        host = activity
        wanted = enabled
        if (!enabled) {
            deactivate()
            visibility = GONE
            return
        }
        visibility = VISIBLE
        lastSessionId = sessionId
        if (!hasRecordAudioPermission(activity)) {
            deactivate()
            statusMessage = "音频频谱需要录音权限"
            if (!permissionPrompted) {
                permissionPrompted = true
                onPermissionNeeded?.invoke(activity)
            }
            invalidate()
            return
        }
        statusMessage = ""
        if (sessionId != activeSession || visualizer == null) {
            bindVisualizer(sessionId)
        }
        invalidate()
    }

    fun onPermissionResult(granted: Boolean) {
        val activity = host ?: return
        if (granted) {
            statusMessage = ""
            update(activity, lastSessionId, wanted)
        } else {
            statusMessage = "音频频谱需要录音权限"
            deactivate()
            invalidate()
        }
    }

    fun release() {
        handler.removeCallbacks(invalidateRunnable)
        deactivate()
        host = null
        wanted = false
        permissionPrompted = false
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            barPaint.shader = LinearGradient(
                0f, h.toFloat(), 0f, 0f,
                intArrayOf(0xFF22D3EE.toInt(), 0xFF3B82F6.toInt(), 0xFFA855F7.toInt()),
                null, Shader.TileMode.CLAMP,
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (statusMessage.isNotEmpty()) {
            canvas.drawText(statusMessage, width / 2f, height / 2f, hintPaint)
            return
        }
        if (visualizer == null) return
        val density = context.resources.displayMetrics.density
        val chartWidth = (width * 0.66f).coerceAtMost(900 * density)
        val barAreaHeight = (150 * density).coerceAtMost(height * 0.35f)
        val left = (width - chartWidth) / 2f
        val centerY = height / 2f
        val bottom = centerY + barAreaHeight / 2f
        val step = chartWidth / barCount
        val barWidth = step * 0.62f
        canvas.drawText("广播 · 实时音频频谱", width / 2f, centerY - barAreaHeight / 2f - 18 * density, labelPaint)
        for (i in 0 until barCount) {
            val x = left + i * step + (step - barWidth) / 2f
            val barHeight = max(2 * density, levels[i] * barAreaHeight)
            canvas.drawRect(x, bottom - barHeight, x + barWidth, bottom, barPaint)
            val peakY = bottom - max(3 * density, peaks[i] * barAreaHeight)
            canvas.drawRect(x, peakY - 2 * density, x + barWidth, peakY, peakPaint)
        }
    }

    private fun bindVisualizer(sessionId: Int) {
        deactivate()
        val candidates = intArrayOf(sessionId, 0)
        for (candidate in candidates) {
            if (candidate != sessionId && sessionId == 0) continue
            try {
                val vis = Visualizer(candidate)
                val range = vis.captureSizeRange
                val size = (range?.get(0) ?: 128).coerceAtLeast(128)
                vis.captureSize = size
                vis.setDataCaptureListener(listener, 20, false, true)
                if (vis.setEnabled(true) == Visualizer.SUCCESS) {
                    visualizer = vis
                    activeSession = candidate
                    return
                }
                vis.release()
            } catch (_: Throwable) {
                // 部分 TV 音频 offload 路径不支持 Visualizer，尝试全局输出混音
            }
        }
        statusMessage = "当前设备不支持音频频谱"
    }

    private fun deactivate() {
        visualizer?.run {
            try {
                setEnabled(false)
                setDataCaptureListener(null, 0, false, false)
            } catch (_: Throwable) {
            }
            release()
        }
        visualizer = null
        activeSession = Int.MIN_VALUE
        levels.fill(0f)
        peaks.fill(0f)
    }

    /** 对数分桶，让低频与高频在柱状图上分布更均匀 */
    private fun binRange(index: Int, bins: Int): Int {
        val maxBin = (bins * 0.75f).toInt().coerceAtLeast(1)
        val ratio = index.toFloat() / barCount
        return (maxBin * (Math.pow(2.0, 5.0 * ratio.toDouble()) - 1.0) / 31.0).toInt().coerceIn(0, maxBin - 1)
    }

    companion object {
        const val RECORD_AUDIO_REQUEST_CODE = 4301

        @SuppressLint("NewApi")
        fun hasRecordAudioPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < 23 ||
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        @SuppressLint("NewApi")
        fun requestRecordAudioPermission(activity: Activity) {
            if (Build.VERSION.SDK_INT >= 23) {
                activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQUEST_CODE)
            }
        }
    }
}

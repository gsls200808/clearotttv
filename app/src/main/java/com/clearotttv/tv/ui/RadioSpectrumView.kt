package com.clearotttv.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/**
 * 广播频道的轻量装饰性频谱动画（不采集真实音频、不申请权限、不依赖播放器接口）。
 * 仅使用 API 18 可用接口，standard 与 lite 共用。
 */
class RadioSpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val barCount = 32
    private val levels = FloatArray(barCount)
    private val peaks = FloatArray(barCount)
    private val phases = FloatArray(barCount) { Math.random().toFloat() * 6.28f }
    private val speeds = FloatArray(barCount) { 0.035f + Math.random().toFloat() * 0.055f }
    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            for (i in 0 until barCount) {
                phases[i] += speeds[i]
                if (phases[i] > 6.28f) phases[i] -= 6.28f
                // 中低频能量略高，两端收窄，形成常见频谱轮廓
                val envelope = 0.45f + 0.55f * sin(Math.PI * (i + 1) / (barCount + 1).toDouble()).toFloat()
                val wave = 0.32f + 0.68f * abs(sin(phases[i] + i * 0.27f))
                val target = (wave * envelope * 0.85f + Math.random().toFloat() * 0.12f).coerceIn(0.05f, 1f)
                levels[i] = levels[i] * 0.62f + target * 0.38f
                peaks[i] = max(levels[i], peaks[i] - 0.016f)
            }
            invalidate()
            handler.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0FFFFFF.toInt() }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3E5E7EB.toInt()
        textSize = 14f * context.resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }

    init {
        setBackgroundColor(Color.BLACK)
    }

    /** 黑底遮罩：广播无视频流时遮住残留的电视画面 */
    fun setBackdrop(visible: Boolean) {
        if (visible) {
            visibility = VISIBLE
        } else {
            setActive(false)
            visibility = GONE
        }
    }

    /** 仅在广播已有可播放流时启动动画 */
    fun setActive(active: Boolean) {
        if (active == running) return
        running = active
        if (active) {
            handler.post(tick)
        } else {
            handler.removeCallbacks(tick)
            levels.fill(0f)
            peaks.fill(0f)
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        running = false
        handler.removeCallbacks(tick)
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
        if (!running) return
        val density = context.resources.displayMetrics.density
        val chartWidth = (width * 0.66f).coerceAtMost(900 * density)
        val barAreaHeight = (150 * density).coerceAtMost(height * 0.35f)
        val left = (width - chartWidth) / 2f
        val centerY = height / 2f
        val bottom = centerY + barAreaHeight / 2f
        val step = chartWidth / barCount
        val barWidth = step * 0.62f
        canvas.drawText("广播 · 音频频谱", width / 2f, centerY - barAreaHeight / 2f - 18 * density, labelPaint)
        for (i in 0 until barCount) {
            val x = left + i * step + (step - barWidth) / 2f
            val barHeight = max(2 * density, levels[i] * barAreaHeight)
            canvas.drawRect(x, bottom - barHeight, x + barWidth, bottom, barPaint)
            val peakY = bottom - max(3 * density, peaks[i] * barAreaHeight)
            canvas.drawRect(x, peakY - 2 * density, x + barWidth, peakY, peakPaint)
        }
    }

    companion object {
        private const val FRAME_INTERVAL_MS = 55L
    }
}

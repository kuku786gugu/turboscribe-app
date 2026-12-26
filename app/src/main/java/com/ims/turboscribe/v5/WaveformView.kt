package com.ims.turboscribe.v5

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var peaks: FloatArray = FloatArray(0)
    private var speechFlags: BooleanArray = BooleanArray(0)
    private var playheadFraction: Float = -1f

    private val speechPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_mint)
        style = Paint.Style.FILL
    }
    private val silencePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.stroke_subtle)
        style = Paint.Style.FILL
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_coral)
        strokeWidth = 4f
    }
    private val barRect = RectF()

    fun setAnalysis(analysis: AudioAnalysis) {
        peaks = analysis.waveformPeaks
        val count = peaks.size
        speechFlags = BooleanArray(count)
        val dur = analysis.durationMs.coerceAtLeast(1L).toFloat()
        for (i in 0 until count) {
            val tMs = ((i.toFloat() / count.coerceAtLeast(1)) * dur).toLong()
            speechFlags[i] = analysis.speechSegments.any { tMs in it.startMs..it.endMs }
        }
        playheadFraction = -1f
        invalidate()
    }

    fun setPlayhead(fraction: Float) {
        playheadFraction = fraction.coerceIn(-1f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (peaks.isEmpty() || width <= 0 || height <= 0) return

        val n = peaks.size
        val step = width.toFloat() / n
        val barWidth = (step * 0.62f).coerceAtLeast(2f)
        val centerY = height / 2f
        val maxHalfH = (height * 0.44f).coerceAtLeast(4f)
        val radius = barWidth / 2f

        for (i in 0 until n) {
            val amp = peaks[i].coerceIn(0.08f, 1.0f)
            val halfH = amp * maxHalfH
            val left = i * step + (step - barWidth) / 2f
            barRect.set(left, centerY - halfH, left + barWidth, centerY + halfH)
            val paint = if (i < speechFlags.size && speechFlags[i]) speechPaint else silencePaint
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }

        if (playheadFraction in 0f..1f) {
            val x = playheadFraction * width
            canvas.drawLine(x, 0f, x, height.toFloat(), playheadPaint)
        }
    }
}

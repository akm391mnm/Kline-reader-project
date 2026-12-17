package com.kob.waveklinereader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import java.util.ArrayDeque
import kotlin.math.sin

// Multi-line "heartbeat" chart. Live mode: newest data at the right edge,
// everything flows to the left in real time (like a dyno screen). Run mode:
// a saved run is drawn whole, fitted to the width.
class WaveGraphView(ctx: Context) : View(ctx) {
    val colors = IntArray(GraphSeries.COUNT) { Color.GRAY }
    val visibleSeries = BooleanArray(GraphSeries.COUNT) { true }
    var gridColor = 0x33888888
    var textColor = Color.GRAY
    var hint: String = ""
    var windowMs = 30_000L

    private var liveSrc: ArrayDeque<GraphSample>? = null
    private var runData: List<GraphSample>? = null
    private var animating = false
    private val d = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.6f * d
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f * d }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    private val tick = object : Runnable {
        override fun run() {
            invalidate()
            if (animating) postDelayed(this, 33)
        }
    }

    fun showLive(src: ArrayDeque<GraphSample>) {
        runData = null
        liveSrc = src
        setAnimating(true)
        invalidate()
    }

    fun showRun(data: List<GraphSample>) {
        liveSrc = null
        runData = data
        setAnimating(false)
        invalidate()
    }

    fun setAnimating(on: Boolean) {
        animating = on && runData == null
        removeCallbacks(tick)
        if (animating && isAttachedToWindow) post(tick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animating) post(tick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val x0 = 40f * d
        val x1 = w - 24f * d
        val y0 = 8f * d
        val y1 = h - 20f * d
        val run = runData
        val src = liveSrc
        val now = SystemClock.elapsedRealtime()
        val tStart: Long
        val tEnd: Long
        if (run != null) {
            tStart = 0L
            tEnd = maxOf(run.lastOrNull()?.t ?: 0L, 1000L)
        } else {
            tEnd = now
            tStart = now - windowMs
        }
        val span = (tEnd - tStart).toFloat()

        // Grid + time labels
        gridPaint.color = gridColor
        for (i in 0..4) {
            val y = y1 - (y1 - y0) * i / 4f
            c.drawLine(x0, y, x1, y, gridPaint)
        }
        textPaint.color = textColor
        for (i in 0..5) {
            val x = x0 + (x1 - x0) * i / 5f
            c.drawLine(x, y0, x, y1, gridPaint)
            val label: String
            if (run != null) {
                val sec = span * i / 5f / 1000f
                label = if (span > 20000f) String.format("%.0fs", sec) else String.format("%.1fs", sec)
            } else {
                label = if (i == 5) "ตอนนี้" else String.format("-%.0fs", windowMs * (5 - i) / 5000f)
            }
            textPaint.textAlign = if (i == 5) Paint.Align.RIGHT else Paint.Align.CENTER
            c.drawText(label, if (i == 5) x1 + 20f * d else x, h - 5f * d, textPaint)
        }

        // With exactly one line visible, label the left axis with its real values
        var visCount = 0
        var only = 0
        for (i in 0 until GraphSeries.COUNT) if (visibleSeries[i]) { visCount++; only = i }
        if (visCount == 1) {
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = colors[only]
            for (k in 0..4) {
                val v = GraphSeries.MIN[only] + (GraphSeries.MAX[only] - GraphSeries.MIN[only]) * k / 4f
                c.drawText(GraphSeries.fmt(only, v), x0 - 5f * d, y1 - (y1 - y0) * k / 4f + 3.5f * d, textPaint)
            }
        }

        val seq: Iterable<GraphSample> = run ?: src ?: emptyList()
        val last = src?.peekLast()
        val fresh = run == null && last != null && now - last.t < 2500L

        c.save()
        c.clipRect(x0, y0 - 4f * d, x1 + 10f * d, y1 + 4f * d)
        val pulse = 0.5f + 0.5f * sin(now / 220.0).toFloat()
        for (i in 0 until GraphSeries.COUNT) {
            if (!visibleSeries[i]) continue
            path.reset()
            val lo = GraphSeries.MIN[i]
            val range = GraphSeries.MAX[i] - lo
            var gap = true
            var have = false
            var ly = 0f
            var lx = 0f
            for (s in seq) {
                if (s.t < tStart - 2000L) continue
                val v = s.v[i]
                if (v.isNaN()) { gap = true; continue }
                val x = x0 + (s.t - tStart) / span * (x1 - x0)
                val y = y1 - ((v - lo) / range).coerceIn(0f, 1f) * (y1 - y0)
                if (gap) path.moveTo(x, y) else path.lineTo(x, y)
                gap = false
                have = true
                lx = x
                ly = y
            }
            if (!have) continue
            if (fresh) {
                // hold the last value out to the "now" edge, like a trace head
                path.lineTo(x1, ly)
                lx = x1
            }
            linePaint.color = colors[i]
            c.drawPath(path, linePaint)
            if (fresh || run != null) {
                dotPaint.color = colors[i]
                dotPaint.alpha = 70
                c.drawCircle(lx, ly, (5f + 4f * pulse) * d, dotPaint)
                dotPaint.alpha = 255
                c.drawCircle(lx, ly, 3.4f * d, dotPaint)
            }
        }
        c.restore()

        if (run == null && !fresh && hint.isNotEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = textColor
            textPaint.textSize = 13f * d
            c.drawText(hint, (x0 + x1) / 2f, (y0 + y1) / 2f, textPaint)
            textPaint.textSize = 10f * d
        }
    }
}

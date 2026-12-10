// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * The last minute of throughput, as the desktop client draws it: download
 * then upload as smooth lines over a fading fill, on three faint
 * gridlines, scaled so the peak reaches 92% of the height (never below
 * 1 KB/s, so an idle tunnel stays flat).
 */
class TrafficGraphView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    private var samples: List<UvpnState.RateSample> = emptyList()
    private var endMs = 0L

    private val dp = resources.displayMetrics.density
    private val grid = Paint().apply {
        color = context.getColor(R.color.separator)
        strokeWidth = dp
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * dp
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val area = Path()
    private val rxColor = context.getColor(R.color.download)
    private val txColor = context.getColor(R.color.upload)
    private var rxFill: Shader? = null
    private var txFill: Shader? = null

    /** The highest rate in the window, for the "peak" caption. */
    var peak = 0L
        private set

    /** Show @samples, oldest first, in the minute ending at @nowMs. */
    fun setSamples(samples: List<UvpnState.RateSample>, nowMs: Long) {
        this.samples = samples
        endMs = nowMs
        val startMs = nowMs - UvpnState.HISTORY_MS
        peak = samples.filter { it.atMs >= startMs }
            .maxOfOrNull { max(it.rxRate, it.txRate) } ?: 0L
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rxFill = gradient(context.getColor(R.color.download), h)
        txFill = gradient(context.getColor(R.color.upload), h)
    }

    /** From 32% of @color at the top to nothing at the bottom. */
    private fun gradient(color: Int, h: Int): Shader {
        val r = Color.red(color); val g = Color.green(color); val b = Color.blue(color)
        return LinearGradient(0f, 0f, 0f, h.toFloat(), Color.argb(82, r, g, b),
            Color.argb(0, r, g, b), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        for (i in 1..3) {
            val y = h * i / 4
            canvas.drawLine(0f, y, w, y, grid)
        }
        if (samples.size < 2) return
        val scale = max(peak, 1024L).toFloat() / 0.92f
        draw(canvas, w, h, scale, rxColor, rxFill) { it.rxRate }
        draw(canvas, w, h, scale, txColor, txFill) { it.txRate }
    }

    private fun draw(
        canvas: Canvas, w: Float, h: Float, scale: Float, color: Int, shader: Shader?,
        rate: (UvpnState.RateSample) -> Long,
    ) {
        val startMs = endMs - UvpnState.HISTORY_MS
        fun x(s: UvpnState.RateSample) = (s.atMs - startMs).toFloat() / UvpnState.HISTORY_MS * w
        // half a stroke clear of the bottom, so an idle line shows whole
        val base = h - line.strokeWidth / 2
        fun y(s: UvpnState.RateSample) = base - rate(s) / scale * base

        // cubic segments with both control points at the horizontal midpoint
        path.reset()
        path.moveTo(x(samples[0]), y(samples[0]))
        for (i in 1 until samples.size) {
            val px = x(samples[i - 1]); val py = y(samples[i - 1])
            val cx = x(samples[i]); val cy = y(samples[i])
            val mx = (px + cx) / 2
            path.cubicTo(mx, py, mx, cy, cx, cy)
        }
        area.set(path)
        area.lineTo(x(samples.last()), h)
        area.lineTo(x(samples[0]), h)
        area.close()

        fill.shader = shader
        line.color = color
        canvas.save()
        canvas.clipRect(0f, 0f, w, h)
        canvas.drawPath(area, fill)
        canvas.drawPath(path, line)
        canvas.restore()
    }
}

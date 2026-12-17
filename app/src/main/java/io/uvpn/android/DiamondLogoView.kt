// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * The uvpn logo, a diamond outline around a smaller filled diamond, drawn
 * as the desktop client draws it.  As the status orb its colours follow
 * the connection and, while not idle, a soft halo pulses around it: slowly
 * when connected, faster while connecting.  A flavour with a logo shows
 * it there instead, inside a ring that carries the same.  As a profile
 * mark it is small, without a halo, filled only when the profile is the
 * selected one.
 */
class DiamondLogoView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    enum class Mode { IDLE, CONNECTING, CONNECTED }

    private enum class Style { ORB, ROW_SELECTED, ROW_UNSELECTED }

    private var style: Style
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outer = Path()
    private val inner = Path()
    // the flavour's logo, for the orb; null: the diamond
    private val logo: Drawable? =
        if (resources.getBoolean(R.bool.flavour_has_logo)) context.getDrawable(R.drawable.flavour_logo)
        else null

    /** Connection state shown by the orb; ignored by the row styles. */
    var mode = Mode.IDLE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** For the row styles: filled when the profile is the selected one. */
    fun setRowSelected(selected: Boolean) {
        val s = if (selected) Style.ROW_SELECTED else Style.ROW_UNSELECTED
        if (style == Style.ORB || style == s) return
        style = s
        invalidate()
    }

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.DiamondLogoView)
        style = Style.entries[a.getInt(R.styleable.DiamondLogoView_logoStyle, 0)]
        a.recycle()
    }

    private fun color(id: Int) = context.getColor(id)

    private fun diamond(path: Path, cx: Float, cy: Float, r: Float) {
        path.reset()
        path.moveTo(cx, cy - r)
        path.lineTo(cx + r, cy)
        path.lineTo(cx, cy + r)
        path.lineTo(cx - r, cy)
        path.close()
    }

    /** No pulse when the user turned animations off. */
    private fun animationsOn() = Settings.Global.getFloat(
        context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) != 0f

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val half = min(width, height) / 2f
        if (style == Style.ORB) drawOrb(canvas, cx, cy, half) else drawMark(canvas, cx, cy, half)
    }

    private fun drawOrb(canvas: Canvas, cx: Float, cy: Float, half: Float) {
        // the halo reaches about 0.3 r past the outline
        val r = half / 1.3f
        val (edge, core) = when (mode) {
            Mode.IDLE -> color(R.color.orb_off) to color(R.color.orb_off)
            Mode.CONNECTING -> color(R.color.warn) to color(R.color.upload)
            Mode.CONNECTED -> color(R.color.orb_on) to color(R.color.download)
        }
        if (logo != null) {
            outer.reset()
            outer.addCircle(cx, cy, r, Path.Direction.CW)
        } else {
            diamond(outer, cx, cy, r)
            diamond(inner, cx, cy, r * 0.43f)
        }
        paint.style = Paint.Style.STROKE

        if (mode != Mode.IDLE) {
            val animate = animationsOn()
            val speed = if (mode == Mode.CONNECTED) 1.6 else 4.0
            val t = SystemClock.uptimeMillis() / 1000.0
            val pulse = if (animate) 0.5 + 0.5 * sin(t * speed) else 0.5
            for (i in 6 downTo 1) {
                paint.color = edge
                paint.alpha = (255 * 0.035 * (7 - i) * (0.6 + 0.4 * pulse)).toInt()
                paint.strokeWidth = r * (0.065f + i * 0.087f)
                canvas.drawPath(outer, paint)
            }
            // the next frame, at about 30 per second, only while shown
            if (animate && isAttachedToWindow && windowVisibility == VISIBLE)
                postInvalidateDelayed(33)
        }

        paint.color = edge
        paint.alpha = if (mode == Mode.IDLE) 179 else 255
        paint.strokeWidth = r * 0.076f
        canvas.drawPath(outer, paint)

        if (logo != null) {
            // the logo's box, inside the ring with a margin
            val h = (r * 0.62f).toInt()
            logo.setBounds(cx.toInt() - h, cy.toInt() - h, cx.toInt() + h, cy.toInt() + h)
            logo.alpha = if (mode == Mode.IDLE) 179 else 255
            logo.draw(canvas)
            return
        }
        paint.style = Paint.Style.FILL
        paint.color = core
        paint.alpha = if (mode == Mode.IDLE) 128 else 255
        canvas.drawPath(inner, paint)
    }

    private fun drawMark(canvas: Canvas, cx: Float, cy: Float, half: Float) {
        val stroke = half * 0.15f
        val r = half - stroke
        diamond(outer, cx, cy, r)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        if (style == Style.ROW_SELECTED) {
            paint.color = color(R.color.accent)
            canvas.drawPath(outer, paint)
            diamond(inner, cx, cy, r * 0.43f)
            paint.style = Paint.Style.FILL
            paint.color = color(R.color.download)
            canvas.drawPath(inner, paint)
        } else {
            paint.color = color(R.color.text_dim)
            paint.alpha = 128
            canvas.drawPath(outer, paint)
        }
    }
}

package com.shreyas.wizsync.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.KeyEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.sync.Zone

/**
 * A drawing of the TV screen at its real shape (from its resolution) with the part of it each bulb follows.
 * The D-pad moves [zone] in steps of [STEP]; Select calls [onSelect]. Down on the bottom edge leaves the map so
 * the dialog's buttons can be reached.
 */
class ScreenMapView(
    context: Context,
    private val screenW: Int,
    private val screenH: Int,
    private val bulbName: String,
    /** Where the other bulbs sit, drawn faintly so the new spot can be chosen around them. */
    private val others: List<Pair<String, Zone>>,
    initial: Zone,
    private val onMove: (Zone) -> Unit,
    private val onSelect: () -> Unit,
) : View(context) {
    var zone: Zone = initial
        set(value) {
            field = value
            onMove(value)
            invalidate()
        }

    private val dp = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.wiz_accent)
    private val screenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.wiz_background) }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = ContextCompat.getColor(context, R.color.wiz_border)
    }
    private val gridPaint = Paint().apply {
        style = Paint.Style.STROKE; strokeWidth = 1 * dp; color = ContextCompat.getColor(context, R.color.wiz_border)
        pathEffect = DashPathEffect(floatArrayOf(4 * dp, 6 * dp), 0f)
    }
    private val otherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = ContextCompat.getColor(context, R.color.wiz_text_dim)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; alpha = 70 }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = accent }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.wiz_text); textSize = 16 * dp }
    private val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.wiz_text_muted); textSize = 13 * dp }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        minimumHeight = (260 * dp).toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * screenH.toFloat() / screenW).toInt() + (28 * dp).toInt()
        setMeasuredDimension(w, h)
    }

    private fun screenRect(): RectF {
        val top = 24 * dp
        val w = width.toFloat()
        val h = w * screenH / screenW
        val maxH = height - top
        return if (h <= maxH) RectF(0f, top, w, top + h) else (maxH * screenW / screenH).let { RectF((w - it) / 2, top, (w + it) / 2, top + maxH) }
    }

    private fun RectF.part(z: Zone) = RectF(left + z.x0 * width(), top + z.y0 * height(), left + z.x1 * width(), top + z.y1 * height())

    override fun onDraw(canvas: Canvas) {
        val s = screenRect()
        canvas.drawText("Your TV screen · $screenW × $screenH", s.left, s.top - 8 * dp, muted)
        canvas.drawRoundRect(s, 6 * dp, 6 * dp, screenPaint)
        for (i in 1 until 3) {
            canvas.drawLine(s.left + s.width() * i / 3, s.top, s.left + s.width() * i / 3, s.bottom, gridPaint)
            canvas.drawLine(s.left, s.top + s.height() * i / 3, s.right, s.top + s.height() * i / 3, gridPaint)
        }
        val inset = 4 * dp
        for ((name, z) in others) {
            val r = s.part(z).apply { inset(inset, inset) }
            canvas.drawRoundRect(r, 4 * dp, 4 * dp, otherPaint)
            canvas.drawText(name, r.left + 6 * dp, r.bottom - 6 * dp, muted)
        }
        val r = s.part(zone).apply { inset(inset / 2, inset / 2) }
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, fillPaint)
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, boxPaint.apply { alpha = if (isFocused) 255 else 150 })
        canvas.drawText(bulbName, r.left + 8 * dp, r.top + 22 * dp, text)
        canvas.drawText(zone.label, r.left + 8 * dp, r.top + 40 * dp, muted)
        canvas.drawRoundRect(s, 6 * dp, 6 * dp, edgePaint)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // a whole-screen bulb starts moving as a quarter from the middle
        val base = if (zone.isFull) Zone.CENTER else zone
        val next = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> base.moved(-STEP, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> base.moved(STEP, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> base.moved(0f, -STEP)
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (!zone.isFull && zone.y1 >= 1f - 1e-4f) return false // at the bottom: on to the buttons
                base.moved(0f, STEP)
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                onSelect(); return true
            }
            else -> return super.onKeyDown(keyCode, event)
        }
        if (next != zone) zone = next
        return true
    }

    companion object {
        /** One twelfth: thirds and halves both land on it. */
        const val STEP = 1f / 12f
    }
}

package com.shreyas.wizsync.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.KeyEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.sync.PlacementGradient
import com.shreyas.wizsync.tv.sync.Zone

/**
 * A drawing of the TV screen at its real shape (from its resolution) with the part of it each bulb follows. The screen
 * is filled with the [PlacementGradient], the same colours the bulb being placed shows, so the lamp's colour tells
 * where its box sits.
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
    private val aspect = screenW.toFloat() / screenH
    /** The gradient, small and drawn filtered; fully opaque so it matches the bulb. */
    private val gradient: Bitmap = Bitmap.createBitmap(GRAD_W, GRAD_H, Bitmap.Config.ARGB_8888).apply {
        val px = IntArray(GRAD_W * GRAD_H) { i ->
            val x = (i % GRAD_W + 0.5f) / GRAD_W; val y = (i / GRAD_W + 0.5f) / GRAD_H
            PlacementGradient.colorAt(x, y, aspect) or 0xFF000000.toInt()
        }
        setPixels(px, 0, GRAD_W, 0, 0, GRAD_W, GRAD_H)
    }
    private val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path()
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = ContextCompat.getColor(context, R.color.wiz_border)
    }
    private val otherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = Color.argb(200, 0, 0, 0)
        pathEffect = DashPathEffect(floatArrayOf(6 * dp, 4 * dp), 0f)
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6 * dp; color = Color.argb(153, 0, 0, 0) }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = Color.WHITE }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 0, 0, 0) }
    private val swatchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val swatchEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 16 * dp }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * dp }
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

    /** [label] in white on a dark rounded pill with its text baseline at ([x], [y]); returns the pill's right edge. */
    private fun Canvas.pill(label: String, x: Float, y: Float, paint: Paint, extraRight: Float = 0f): Float {
        val padH = 6 * dp; val padV = 4 * dp
        val w = paint.measureText(label)
        val rect = RectF(x - padH, y + paint.ascent() - padV, x + w + padH + extraRight, y + paint.descent() + padV)
        drawRoundRect(rect, rect.height() / 2, rect.height() / 2, pillPaint)
        drawText(label, x, y, paint)
        return x + w
    }

    override fun onDraw(canvas: Canvas) {
        val s = screenRect()
        canvas.drawText("Your TV screen · $screenW × $screenH", s.left, s.top - 8 * dp, muted)
        canvas.save()
        clip.reset(); clip.addRoundRect(s, 6 * dp, 6 * dp, Path.Direction.CW)
        canvas.clipPath(clip)
        canvas.drawBitmap(gradient, null, s, gradPaint)
        canvas.restore()
        val inset = 4 * dp
        for ((name, z) in others) {
            val r = s.part(z).apply { inset(inset, inset) }
            canvas.drawRoundRect(r, 4 * dp, 4 * dp, otherPaint)
            canvas.pill(name, r.left + 10 * dp, r.bottom - 10 * dp, small)
        }
        val r = s.part(zone).apply { inset(inset / 2, inset / 2) }
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, shadowPaint)
        canvas.drawRoundRect(r, 4 * dp, 4 * dp, boxPaint.apply { alpha = if (isFocused) 255 else 150 })
        val sw = 12 * dp
        val nameEnd = canvas.pill(bulbName, r.left + 12 * dp, r.top + 24 * dp, text, extraRight = sw + 6 * dp)
        swatchPaint.color = PlacementGradient.colorFor(zone, aspect) or 0xFF000000.toInt()
        val cy = r.top + 24 * dp + (text.ascent() + text.descent()) / 2
        canvas.drawCircle(nameEnd + 6 * dp + sw / 2, cy, sw / 2, swatchPaint)
        canvas.drawCircle(nameEnd + 6 * dp + sw / 2, cy, sw / 2, swatchEdge)
        canvas.pill(zone.label, r.left + 12 * dp, r.top + 48 * dp, small)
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
        private const val GRAD_W = 64
        private const val GRAD_H = 36
    }
}

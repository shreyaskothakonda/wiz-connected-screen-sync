package com.shreyas.wizsync.tv.debug

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.View

/** The same 3.1 s red/green cycle with a moving phase bar as the test video, drawn by the UI on every frame. */
class PhaseActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(PhaseView(this))
    }

    private class PhaseView(c: Context) : View(c) {
        private val p = Paint()
        override fun onDraw(canvas: Canvas) {
            val tc = SystemClock.uptimeMillis() % 3100L
            val w = width.toFloat(); val h = height.toFloat()
            canvas.drawColor(if (tc < 1567) Color.RED else Color.GREEN)
            val sh = h * 0.06f
            p.color = Color.rgb(40, 40, 40); canvas.drawRect(0f, 0f, w, sh, p)
            val bw = w * 24f / 640f
            val x = tc / 3100f * (w - bw)
            p.color = Color.WHITE; canvas.drawRect(x, 0f, x + bw, sh, p)
            postInvalidateOnAnimation()
        }
    }
}

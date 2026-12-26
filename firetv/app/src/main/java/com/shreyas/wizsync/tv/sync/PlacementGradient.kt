package com.shreyas.wizsync.tv.sync

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The colour wheel laid over the screen map while placing a bulb. Hue goes round the screen's centre (right edge red,
 * left cyan); colour is full at the edges and fades to white in the middle. The bulb being placed shows the colour
 * under its spot.
 */
object PlacementGradient {
    fun colorAt(x: Float, y: Float, aspect: Float = 16f / 9f): Int {
        var hue = (atan2(0.5f - y, (x - 0.5f) * aspect) * 180.0 / PI).toFloat()
        if (hue < 0f) hue += 360f
        val r = max(abs(x - 0.5f), abs(y - 0.5f)) * 2f // every point on the screen edge is fully out
        val t = ((r - 0.12f) / 0.6f).coerceIn(0f, 1f)
        val c = ColorMath.hsvToRgb((hue / 360f) % 1f, t * t * (3f - 2f * t), 1f) // returns 0..1
        fun ch(v: Float) = (v * 255f).roundToInt().coerceIn(0, 255)
        return (ch(c[0]) shl 16) or (ch(c[1]) shl 8) or ch(c[2])
    }

    fun colorFor(zone: Zone, aspect: Float = 16f / 9f): Int =
        if (zone.isFull) 0xFFFFFF else colorAt((zone.x0 + zone.x1) / 2, (zone.y0 + zone.y1) / 2, aspect)

    /** Full-brightness command for [zone]. */
    fun commandFor(zone: Zone, aspect: Float = 16f / 9f): BulbCommand {
        val c = colorFor(zone, aspect)
        if (c == 0xFFFFFF) return BulbCommand(255, 255, 255, 100, kelvin = 4000)
        val led = VibeTracker.toBulb(floatArrayOf(((c shr 16) and 0xFF).toFloat(), ((c shr 8) and 0xFF).toFloat(), (c and 0xFF).toFloat()))
        return BulbCommand(led[0].roundToInt(), led[1].roundToInt(), led[2].roundToInt(), 100)
    }
}

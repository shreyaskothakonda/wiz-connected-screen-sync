package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.BulbType
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Turns a wanted colour (screen-coded, largest channel 255) into the RGB values a bulb must be sent to show it.
 *
 * Measured by camera on the owner's WiZ and Wipro (Tuya) bulbs, 27 Dec 2026: their blue LED is far stronger than
 * the screen's blue, so RGB 255,255,255 lights the room violet (4000 K white is neutral) and skin, lamp light and
 * pink all came out purple. Red and green also need a curve, steeper for blue. Each channel is sent as
 * 255 · gain · (value / 255) ^ exponent, then rescaled so the largest channel is 255 again (brightness is set by
 * dimming, separately). The WiZ bulb ran redder than the Wipro ones, hence its lower red gain.
 */
data class BulbResponse(val gain: FloatArray, val exponent: FloatArray) {
    fun drive(c: BulbCommand): BulbCommand {
        if (c.isWhite) return c
        val v = intArrayOf(c.r, c.g, c.b)
        val out = FloatArray(3) { i -> gain[i] * (v[i].coerceIn(0, 255) / 255f).pow(exponent[i]) }
        val mx = out.max()
        if (mx <= 0f) return c
        val s = 255f / mx
        return c.copy(r = (out[0] * s).roundToInt(), g = (out[1] * s).roundToInt(), b = (out[2] * s).roundToInt())
    }

    companion object {
        val WIZ = BulbResponse(floatArrayOf(0.65f, 1f, 0.55f), floatArrayOf(1.6f, 1.3f, 2.4f))
        val TUYA = BulbResponse(floatArrayOf(1f, 1f, 0.65f), floatArrayOf(1.6f, 1.3f, 2.4f))
        fun of(type: BulbType) = if (type == BulbType.TUYA) TUYA else WIZ
    }
}

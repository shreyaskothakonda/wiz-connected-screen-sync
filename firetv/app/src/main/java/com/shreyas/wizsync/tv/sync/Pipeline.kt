package com.shreyas.wizsync.tv.sync

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * One update for a bulb: an RGB colour (0..255) plus a dimming level (10..100, or down to 1 for white). When [kelvin] is above 0 the bulb
 * shows real white light at that colour temperature instead, and r/g/b only describe the colour for the UI.
 */
data class BulbCommand(val r: Int, val g: Int, val b: Int, val dimming: Int, val kelvin: Int = 0) {
    val isWhite: Boolean get() = kelvin > 0
}

/** The "warm white" used by the stop action: real 2700 K white (r/g/b are its look on screen). */
val WARM_WHITE = BulbCommand(255, 214, 170, 80, kelvin = 2700)

private val NEAR_BLACK_FALLBACK_WHITE: Rgb = floatArrayOf(255f, 255f, 255f)

/**
 * Colour state for one screen zone: extraction -> saturation -> smoothing -> lead prediction -> bulb values.
 * Port of _Pipeline in app/engine.py. [clock] returns nanoseconds and is injectable for tests.
 */
class Pipeline(val clock: () -> Long = System::nanoTime) {
    private var smoothed: Rgb? = null
    private var vel: Rgb = floatArrayOf(0f, 0f, 0f)
    private var prevCenter: Rgb? = null
    private var prevTime = 0L
    private var lastSent: BulbCommand? = null
    private var white = false
    private val vibe by lazy { VibeTracker(clock) }

    /**
     * Returns the command to send, or null when the dead-band says the bulbs are already close enough.
     * [cropBars] lets a caller that already trimmed the bars (before cutting out a zone) skip doing it again.
     * [brightness] is the preset's slider value: the min brightness for FOLLOW, the fixed level for FIXED.
     */
    fun step(frame: Frame, preset: Preset, brightness: Int, cropBars: Boolean = preset.ignoreBlackBars): BulbCommand? {
        val source = if (cropBars) ColorMath.cropBlackBars(frame) else frame
        if (preset.mode == Mode.VIBE) return deadBand(vibe.step(source, preset, brightness))
        val raw = ColorMath.boostSaturation(preset.mode.extract(source), preset.saturation)
        val s = ColorMath.smooth(smoothed, raw, preset.smoothing.pow(10f / preset.rate))
        smoothed = s

        val now = clock()
        val prevC = prevCenter
        if (prevC != null && now > prevTime) {
            val dt = (now - prevTime) / 1e9f
            val inst = FloatArray(3) { (s[it] - prevC[it]) / dt }
            vel = ColorMath.smooth(vel, inst, 0.6f) // damp noise in the velocity estimate
        }
        prevCenter = s
        prevTime = now

        val leadSeconds = preset.leadMs / 1000f
        val target = FloatArray(3) { (s[it] + vel[it] * leadSeconds).coerceIn(0f, 255f) }
        val level = ColorMath.brightnessOf(target)

        val prev = lastSent
        val rgb: Rgb = if (level < 0.02f) {
            // near-black frame: when brightness follows the picture, real white at the lowest dimming (close to off),
            // whatever was showing before; fixed-brightness presets keep the last hue instead
            white = preset.brightnessMode == BrightnessMode.FOLLOW || white || prev == null
            prev?.let { floatArrayOf(it.r.toFloat(), it.g.toFloat(), it.b.toFloat()) } ?: NEAR_BLACK_FALLBACK_WHITE
        } else {
            white = ColorMath.isWhiteish(target, preset.saturation, white)
            FloatArray(3) { target[it] / level } // normalise; brightness goes via dimming
        }

        val dimFloat = when {
            preset.brightnessMode == BrightnessMode.FIXED -> brightness.toFloat()
            // whites, greys and blacks dim with the screen; the min brightness slider is for colours
            white -> 100f * level
            else -> brightness + (100 - brightness) * level
        }
        val kelvin = when {
            !white -> 0
            level >= 0.02f -> ColorMath.whiteKelvin(target)
            else -> prev?.kelvin?.takeIf { it > 0 } ?: ColorMath.NEUTRAL_KELVIN
        }
        val cmd = BulbCommand(
            r = rgb[0].roundToInt(),
            g = rgb[1].roundToInt(),
            b = rgb[2].roundToInt(),
            dimming = dimFloat.roundToInt().coerceIn(if (white) ColorMath.BLACK_DIMMING else 10, 100),
            kelvin = kelvin,
        )

        return deadBand(cmd, if (preset.id == Presets.INSTANT.id) InstantTuning.DEAD_BAND else 2f)
    }

    /** Null when [cmd] is close enough to what was last sent that the bulbs needn't change. */
    private fun deadBand(cmd: BulbCommand, colourBand: Float = 2f): BulbCommand? {
        val last = lastSent
        if (last != null &&
            ColorMath.distance(
                floatArrayOf(cmd.r.toFloat(), cmd.g.toFloat(), cmd.b.toFloat()),
                floatArrayOf(last.r.toFloat(), last.g.toFloat(), last.b.toFloat()),
            ) <= colourBand &&
            abs(cmd.dimming - last.dimming) <= 1 &&
            cmd.isWhite == last.isWhite &&
            abs(cmd.kelvin - last.kelvin) < 150
        ) {
            return null
        }
        lastSent = cmd
        return cmd
    }
}

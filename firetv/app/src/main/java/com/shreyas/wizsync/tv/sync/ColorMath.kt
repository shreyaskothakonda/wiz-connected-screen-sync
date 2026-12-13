package com.shreyas.wizsync.tv.sync

import kotlin.math.roundToInt

/** An RGB colour as three floats in 0..255, in R, G, B order. */
typealias Rgb = FloatArray

/** Port of the colour maths in app/color.py. Pure Kotlin, no Android APIs. */
object ColorMath {
    private const val BUCKETS = 512
    private const val DOMINANT_MIN_MAX = 24
    private const val SATURATED_MIN_MAX = 40
    private const val TOP_FRACTION = 0.05f

    private fun red(p: Int) = (p shr 16) and 0xFF
    private fun green(p: Int) = (p shr 8) and 0xFF
    private fun blue(p: Int) = p and 0xFF
    private fun maxChannel(p: Int) = maxOf(red(p), green(p), blue(p))
    private fun minChannel(p: Int) = minOf(red(p), green(p), blue(p))

    /** Mean colour of every pixel. */
    fun average(f: Frame): Rgb {
        if (f.px.isEmpty()) return floatArrayOf(0f, 0f, 0f)
        var sr = 0L
        var sg = 0L
        var sb = 0L
        for (p in f.px) {
            sr += red(p)
            sg += green(p)
            sb += blue(p)
        }
        val n = f.px.size.toFloat()
        return floatArrayOf(sr / n, sg / n, sb / n)
    }

    /** Most populated colour bucket, weighted toward saturated pixels; ignores near-black. */
    fun dominant(f: Frame): Rgb {
        val scores = DoubleArray(BUCKETS)
        val sumR = DoubleArray(BUCKETS)
        val sumG = DoubleArray(BUCKETS)
        val sumB = DoubleArray(BUCKETS)
        val counts = IntArray(BUCKETS)
        for (p in f.px) {
            val r = red(p)
            val g = green(p)
            val b = blue(p)
            val mx = maxOf(r, g, b)
            if (mx <= DOMINANT_MIN_MAX) continue
            val sat = (mx - minOf(r, g, b)).toDouble() / mx
            val key = (r / 32) * 64 + (g / 32) * 8 + (b / 32)
            scores[key] += 0.05 + sat * sat
            sumR[key] += r
            sumG[key] += g
            sumB[key] += b
            counts[key]++
        }
        var best = -1
        for (k in 0 until BUCKETS) {
            if (counts[k] > 0 && (best < 0 || scores[k] > scores[best])) best = k
        }
        if (best < 0) return floatArrayOf(0f, 0f, 0f)
        val n = counts[best].toDouble()
        return floatArrayOf((sumR[best] / n).toFloat(), (sumG[best] / n).toFloat(), (sumB[best] / n).toFloat())
    }

    /** Mean of the brightest 5% of pixels by perceived luminance; robust to single hot pixels. */
    fun brightest(f: Frame): Rgb {
        val lum = FloatArray(f.px.size) { i ->
            val p = f.px[i]
            0.2126f * red(p) + 0.7152f * green(p) + 0.0722f * blue(p)
        }
        return topMean(f.px, lum)
    }

    /** Mean of the 5% most saturated pixels, ignoring dark ones whose saturation is just noise. */
    fun saturated(f: Frame): Rgb {
        val kept = IntArray(f.px.size)
        var n = 0
        for (p in f.px) {
            if (maxChannel(p) > SATURATED_MIN_MAX) kept[n++] = p
        }
        val candidates = kept.copyOf(n)
        val score = FloatArray(n) { i ->
            val p = candidates[i]
            val mx = maxChannel(p).toFloat()
            val mn = minChannel(p).toFloat()
            ((mx - mn) / mx) * (0.5f + mx / 510f) // mild preference for brighter pixels
        }
        return topMean(candidates, score)
    }

    /** Mean of the top [TOP_FRACTION] of [pixels] by [score] (at least one pixel); [score] is aligned with [pixels]. */
    private fun topMean(pixels: IntArray, score: FloatArray): Rgb {
        if (pixels.isEmpty()) return floatArrayOf(0f, 0f, 0f)
        val k = maxOf(1, (pixels.size * TOP_FRACTION).toInt())
        val sorted = score.copyOf()
        sorted.sort()
        val threshold = sorted[sorted.size - k]
        var above = 0
        for (s in score) if (s > threshold) above++
        var tiesLeft = k - above
        var sr = 0L
        var sg = 0L
        var sb = 0L
        var taken = 0
        for (i in pixels.indices) {
            val take = when {
                score[i] > threshold -> true
                score[i] == threshold && tiesLeft > 0 -> {
                    tiesLeft--
                    true
                }
                else -> false
            }
            if (take) {
                val p = pixels[i]
                sr += red(p)
                sg += green(p)
                sb += blue(p)
                taken++
            }
        }
        return floatArrayOf(sr.toFloat() / taken, sg.toFloat() / taken, sb.toFloat() / taken)
    }

    /**
     * Trims letterbox/pillarbox bars: edge rows and columns whose mean brightness is above [threshold].
     * Returns the full frame if nothing is bright, or if the crop would keep less than [minKeep] of either dimension.
     */
    fun cropBlackBars(f: Frame, threshold: Float = 14f, minKeep: Float = 0.2f): Frame {
        val rowSum = DoubleArray(f.height)
        val colSum = DoubleArray(f.width)
        for (y in 0 until f.height) {
            for (x in 0 until f.width) {
                val p = f.px[y * f.width + x]
                val s = (red(p) + green(p) + blue(p)).toDouble()
                rowSum[y] += s
                colSum[x] += s
            }
        }
        val rows = (0 until f.height).filter { rowSum[it] / (3.0 * f.width) > threshold }
        val cols = (0 until f.width).filter { colSum[it] / (3.0 * f.height) > threshold }
        if (rows.isEmpty() || cols.isEmpty()) return f
        val top = rows.first()
        val left = cols.first()
        val outH = rows.last() - top + 1
        val outW = cols.last() - left + 1
        if (outH < f.height * minKeep || outW < f.width * minKeep) return f
        val out = IntArray(outW * outH)
        for (y in 0 until outH) {
            for (x in 0 until outW) out[y * outW + x] = f.px[(top + y) * f.width + left + x]
        }
        return Frame(outW, outH, out)
    }

    /** The part of [f] a bulb in [zone] follows: any rectangle of it, or the whole frame. */
    fun zoneCrop(f: Frame, zone: Zone): Frame {
        val w = f.width
        val h = f.height
        if (zone.isFull) return f
        val x0 = (zone.x0 * w).roundToInt().coerceIn(0, w)
        val y0 = (zone.y0 * h).roundToInt().coerceIn(0, h)
        val x1 = (zone.x1 * w).roundToInt().coerceIn(x0, w)
        val y1 = (zone.y1 * h).roundToInt().coerceIn(y0, h)
        val outW = x1 - x0
        val outH = y1 - y0
        if (outW <= 0 || outH <= 0) return f
        val out = IntArray(outW * outH)
        for (y in 0 until outH) System.arraycopy(f.px, (y0 + y) * w + x0, out, y * outW, outW)
        return Frame(outW, outH, out)
    }

    /** Scales saturation by [amount] (1.0 = unchanged), clamped to 1. Greys stay grey. */
    fun boostSaturation(c: Rgb, amount: Float): Rgb {
        val r = c[0] / 255f
        val g = c[1] / 255f
        val b = c[2] / 255f
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val d = mx - mn
        val v = mx
        val s = if (mx == 0f) 0f else d / mx
        val h = if (d == 0f) {
            0f
        } else {
            val rc = (mx - r) / d
            val gc = (mx - g) / d
            val bc = (mx - b) / d
            val hue = when {
                r == mx -> bc - gc
                g == mx -> 2f + rc - bc
                else -> 4f + gc - rc
            }
            ((hue / 6f) % 1f + 1f) % 1f
        }
        val rgb = hsvToRgb(h, minOf(1f, s * amount), v)
        return floatArrayOf(rgb[0] * 255f, rgb[1] * 255f, rgb[2] * 255f)
    }

    /** HSV to RGB with all components in 0..1. */
    fun hsvToRgb(h: Float, s: Float, v: Float): Rgb {
        val i = (h * 6f).toInt()
        val f = h * 6f - i
        val p = v * (1f - s)
        val q = v * (1f - s * f)
        val t = v * (1f - s * (1f - f))
        return when (i % 6) {
            0 -> floatArrayOf(v, t, p)
            1 -> floatArrayOf(q, v, p)
            2 -> floatArrayOf(p, v, t)
            3 -> floatArrayOf(p, q, v)
            4 -> floatArrayOf(t, p, v)
            else -> floatArrayOf(v, p, q)
        }
    }

    /** Exponential smoothing: [factor] 0 means no smoothing, closer to 1 means slower. The first value passes through. */
    fun smooth(prev: Rgb?, new: Rgb, factor: Float): Rgb {
        if (prev == null) return new
        return FloatArray(3) { prev[it] * factor + new[it] * (1f - factor) }
    }

    // Whites and greys. Bulbs make "white" from their RGB LEDs as a cold, purple-tinted mix, so near-neutral colours
    // go out as real white light at a colour temperature. Thresholds apply to the colour before the saturation boost,
    // with a gap between entering and leaving white so a borderline scene doesn't flicker. Mirrors app/color.py.
    const val WHITE_ENTER_SAT = 0.12f
    const val WHITE_EXIT_SAT = 0.18f
    const val WHITE_ENTER_CHROMA = 14f
    const val WHITE_EXIT_CHROMA = 20f
    const val NEUTRAL_KELVIN = 4000
    const val MIN_KELVIN = 2700
    const val MAX_KELVIN = 6500

    /** Whites dim down to this on black: as close to off as the bulbs go while staying on. */
    const val BLACK_DIMMING = 1

    /** True for whites, greys and blacks. [boost] is the saturation boost already applied to [c]. */
    fun isWhiteish(c: Rgb, boost: Float = 1f, wasWhite: Boolean = false): Boolean {
        val mx = maxOf(c[0], c[1], c[2])
        val chroma = (mx - minOf(c[0], c[1], c[2])) / maxOf(boost, 1e-6f)
        val sat = if (mx > 0f) chroma / mx else 0f
        return if (wasWhite) sat <= WHITE_EXIT_SAT || chroma <= WHITE_EXIT_CHROMA
        else sat < WHITE_ENTER_SAT || chroma < WHITE_ENTER_CHROMA
    }

    /** Colour temperature for a near-neutral colour: neutral greys 4000 K, bluish ones cooler, reddish ones warmer. */
    fun whiteKelvin(c: Rgb): Int {
        val mx = maxOf(c[0], c[1], c[2])
        if (mx <= 0f) return NEUTRAL_KELVIN
        val tint = (c[2] - c[0]) / mx
        val k = (NEUTRAL_KELVIN + tint * 8000f).coerceIn(MIN_KELVIN.toFloat(), MAX_KELVIN.toFloat())
        return (k / 50f).roundToInt() * 50
    }

    /** Peak channel above which a pixel counts as showing something (capture noise stays below it). */
    const val NO_PICTURE_LEVEL = 6

    /**
     * True when [f] is what a protected app captures as: (almost) every pixel pure black. A dark film scene still has
     * more than [litShare] of its pixels lit (a moon, a lamp, a face), so it is not "no picture".
     */
    fun isNoPicture(f: Frame, litShare: Float = 0.005f): Boolean {
        val allowed = (f.px.size * litShare).toInt()
        var lit = 0
        for (p in f.px) {
            if (maxChannel(p) > NO_PICTURE_LEVEL && ++lit > allowed) return false
        }
        return true
    }

    /** Peak channel as a fraction, 0..1. */
    fun brightnessOf(c: Rgb): Float = maxOf(c[0], c[1], c[2]) / 255f

    /** Chebyshev distance: the largest absolute per-channel difference. */
    fun distance(a: Rgb, b: Rgb): Float = maxOf(
        kotlin.math.abs(a[0] - b[0]),
        kotlin.math.abs(a[1] - b[1]),
        kotlin.math.abs(a[2] - b[2]),
    )
}

/**
 * The extraction strategies, each mapping a frame to one colour. VIBE is the scene-memory tracker in Vibe.kt; Pipeline
 * runs it directly, and its [extract] (the plain average) is only a single-frame fallback.
 */
enum class Mode(val extract: (Frame) -> Rgb) {
    AVERAGE({ ColorMath.average(it) }),
    DOMINANT({ ColorMath.dominant(it) }),
    BRIGHTEST({ ColorMath.brightest(it) }),
    SATURATED({ ColorMath.saturated(it) }),
    VIBE({ ColorMath.average(it) }),
}

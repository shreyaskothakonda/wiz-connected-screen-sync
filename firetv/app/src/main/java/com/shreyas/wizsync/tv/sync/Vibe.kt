package com.shreyas.wizsync.tv.sync

import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Scene-vibe colour, made for live-action film (and fine for animation).
 *
 * The plain modes look at one frame and take its average. That works for cartoons, whose colours are flat and
 * saturated, but film is graded: a night street is dark teal with a few warm lamps, and its average is a dim grey,
 * which the white path then turned into white light. Fast cuts also moved the bulbs instantly, because every
 * frame stood on its own.
 *
 * This tracker keeps a memory of the scene instead of a single frame:
 *
 * 1. **Palette, not average.** Every frame adds its pixels to a 24-bin hue histogram, weighted by area, by how bright
 *    the pixel looks (dim backgrounds count far less than lit subjects) and by how colourful it is. Colours are summed
 *    in linear light, the way light actually mixes, not as gamma-coded screen values. Near-neutral pixels go to a separate neutral pool. The histogram
 *    decays over about two seconds, so it describes the last few seconds of the scene, not the last frame.
 * 2. **The scene's hue.** The biggest hue cluster (peak bin plus neighbours) is the vibe. A different cluster has to beat
 *    it clearly before the bulbs change hue, so a teal-and-orange grade doesn't flip back and forth. The colour is the
 *    real average colour of that cluster's pixels, so it keeps the film's own shade: the preset's
 *    saturation is applied as graded (Movie uses 1, no boost), with only a low floor so a faint tint still reads as
 *    colour. The result is converted back to linear light for the bulbs' LEDs ([toBulb]).
 * 3. **White only for really neutral, lit scenes.** White light is used when the colourful share of the scene is
 *    small and the scene is not dark (snow, an overcast street, a white room). A dark scene with any tint (night, a
 *    blue-lit room) stays coloured, saturated enough to read as colour, and dim. A dark scene with no tint at all
 *    (black and white film) gets a dim warm white.
 * 4. **Brightness from the scene's key.** Dimming follows the smoothed mean luminance. Low-key scenes go below the
 *    preset's floor (a steep curve below mean luminance 0.3) so a night scene is dim on the wall, not a
 *    full-brightness blue.
 * 5. **Black goes close to off.** A black frame dims a colour to its 10% floor and then switches to 1% warm white,
 *    so fades to black and dark gaps don't light the room. (SyncEngine only falls back to its "no picture" colour
 *    after a long run of black.)
 * 6. **Cuts fade, they don't snap.** A cut detector compares a 3x3 grid of mean colours with the last frame. On a cut,
 *    colour and brightness glide to the new shot over the transition time instead of jumping, and the shot-to-shot
 *    alternation of a dialogue scene barely moves the light because both shots feed the same palette.
 *
 * Colour is smoothed in OKLab, so a fade between two hues stays perceptually even. Time constants scale with the
 * preset's smoothing (and so with Intensity and the advanced smoothing override). [clock] returns nanoseconds.
 */
class VibeTracker(val clock: () -> Long = System::nanoTime) {
    private val hist = FloatArray(BINS)
    private val histR = FloatArray(BINS)
    private val histG = FloatArray(BINS)
    private val histB = FloatArray(BINS)
    private var neutralW = 0f
    private var neutralR = 0f
    private var neutralG = 0f
    private var neutralB = 0f

    private var peak = -1
    private var colourful = false
    private var key = -1f
    private var lab: FloatArray? = null
    private var dim = -1f
    private var white = false
    private var kelvin = 0
    private var lastGrid: FloatArray? = null
    private var lastNs = 0L
    private var cutUntilNs = 0L

    /** True while a cut transition is running (for tests and debugging). */
    val inCut: Boolean get() = clock() < cutUntilNs

    /** One frame in, the vibe's bulb command out (before the caller's dead-band). */
    fun step(f: Frame, preset: Preset, brightness: Int): BulbCommand {
        val now = clock()
        val dt = if (lastNs == 0L || now <= lastNs) 1f / preset.rate else ((now - lastNs) / 1e9f).coerceAtMost(0.5f)
        lastNs = now
        val s = preset.smoothing.coerceIn(0f, 0.95f)
        val tauMood = 0.6f + 3.5f * s     // palette memory: ~2.2 s for Movie
        val tauColour = 0.15f + 1.6f * s  // colour glide: ~0.9 s for Movie
        val tauKey = 0.1f + 0.7f * s      // brightness: ~0.4 s for Movie

        val stats = analyse(f)
        val grid = stats.grid
        val prevGrid = lastGrid
        val cut = prevGrid != null && gridDistance(prevGrid, grid) > CUT_DISTANCE
        lastGrid = grid
        if (cut) cutUntilNs = now + (CUT_FADE_S * 1e9f).toLong()
        val cutting = now < cutUntilNs

        // 1. palette memory
        val first = key < 0f
        val decay = if (first) 0f else exp(-dt / tauMood)
        for (i in 0 until BINS) {
            hist[i] = hist[i] * decay + stats.hist[i]
            histR[i] = histR[i] * decay + stats.histR[i]
            histG[i] = histG[i] * decay + stats.histG[i]
            histB[i] = histB[i] * decay + stats.histB[i]
        }
        neutralW = neutralW * decay + stats.neutralW
        neutralR = neutralR * decay + stats.neutralR
        neutralG = neutralG * decay + stats.neutralG
        neutralB = neutralB * decay + stats.neutralB

        // 4. scene key (brightness); a cut uses the slower glide so a jump to a dark shot fades down
        val kTau = if (cutting) maxOf(tauKey, CUT_FADE_S / 2f) else tauKey
        key = if (first) stats.meanLuma else key + (stats.meanLuma - key) * (1f - exp(-dt / kTau))

        // 2. the scene's hue cluster, with hysteresis between rival clusters
        val scores = FloatArray(BINS) { clusterWeight(it) }
        var best = 0
        for (i in 1 until BINS) if (scores[i] > scores[best]) best = i
        if (peak < 0 || scores[best] > scores[peak] * SWITCH_MARGIN) peak = best
        val chromaW = hist.sum()
        val share = if (chromaW + neutralW > 0f) chromaW / (chromaW + neutralW) else 0f

        // 3. colour or white
        val dark = key < DARK_KEY
        val enter = if (dark) DARK_COLOUR_ENTER else COLOUR_ENTER
        val exit = if (dark) DARK_COLOUR_EXIT else COLOUR_EXIT
        colourful = if (colourful) share >= exit else share >= enter

        // a black frame (fade to black, a dark gap between scenes) takes the bulbs close to off: a colour first
        // fades to its 10% floor, then becomes 1% warm white, so it never flashes white on the way down
        val dimTarget: Float
        val black = stats.meanLuma < BLACK_LUMA && preset.brightnessMode == BrightnessMode.FOLLOW
        if (black) {
            if (!white && lab != null && dim > 12f) {
                dimTarget = 10f
            } else {
                if (!white || kelvin == 0) kelvin = DARK_WHITE_KELVIN
                white = true
                dimTarget = ColorMath.BLACK_DIMMING.toFloat()
            }
        } else {
            val level = (key / FULL_KEY).coerceIn(0f, 1f).pow(0.9f)
            val target: FloatArray?   // OKLab target colour, null for white
            var targetKelvin = 0
            if (colourful && scores[peak] > 0f) {
                // soothing: the light may be a little more saturated than the zone as a whole, not a lot more
                // (a small red sign in a grey street should tint the room, not paint it red)
                var tw = neutralW; var tr = neutralR; var tg = neutralG; var tb = neutralB
                for (i in 0 until BINS) { tw += hist[i]; tr += histR[i]; tg += histG[i]; tb += histB[i] }
                val meanSat = if (tw > 0f) satOf(gam(tr / tw), gam(tg / tw), gam(tb / tw)) else 1f
                target = toLab(vivid(clusterColour(peak), preset.saturation, dark, cap = meanSat + SAT_MARGIN))
            } else {
                val n = if (neutralW > 0f) floatArrayOf(gam(neutralR / neutralW), gam(neutralG / neutralW), gam(neutralB / neutralW)) else floatArrayOf(0f, 0f, 0f)
                val tint = tintOf(n[0], n[1], n[2])
                if (dark && tint != null) {
                    target = toLab(vivid(tint, preset.saturation, dark = true))
                } else {
                    target = null
                    targetKelvin = if (dark) DARK_WHITE_KELVIN else ColorMath.whiteKelvin(n)
                }
            }

            // 5. glide
            val cTau = if (cutting) maxOf(tauColour, CUT_FADE_S / 2f) else tauColour
            val a = 1f - exp(-dt / cTau)
            if (target != null) {
                val prev = lab
                lab = if (prev == null || first || white) target else FloatArray(3) { prev[it] + (target[it] - prev[it]) * a }
                white = false
                kelvin = 0
            } else {
                kelvin = if (!white || kelvin == 0) targetKelvin else (kelvin + (targetKelvin - kelvin) * a).roundToInt()
                white = true
            }

            dimTarget = when {
                preset.brightnessMode == BrightnessMode.FIXED -> brightness.toFloat()
                white -> maxOf(ColorMath.BLACK_DIMMING.toFloat(), 100f * level * keyFactor(key))
                else -> (brightness + (100 - brightness) * level) * keyFactor(key)
            }
        }
        val dTau = if (black) minOf(kTau, BLACK_FADE_S) else kTau
        dim = if (dim < 0f) dimTarget else dim + (dimTarget - dim) * (1f - exp(-dt / dTau))

        val rgb = if (white) floatArrayOf(255f, 255f, 255f) else fromLab(lab!!)
        val led = toBulb(rgb)
        return BulbCommand(
            r = led[0].roundToInt().coerceIn(0, 255),
            g = led[1].roundToInt().coerceIn(0, 255),
            b = led[2].roundToInt().coerceIn(0, 255),
            dimming = dim.roundToInt().coerceIn(if (white) ColorMath.BLACK_DIMMING else 10, 100),
            kelvin = if (white) (kelvin / 50f).roundToInt() * 50 else 0,
        )
    }

    private fun clusterWeight(i: Int): Float {
        var w = 0f
        for (d in -CLUSTER..CLUSTER) w += hist[(i + d + BINS) % BINS] * (1f - abs(d) * 0.25f)
        return w
    }

    private fun clusterColour(i: Int): Rgb {
        var w = 0f; var r = 0f; var g = 0f; var b = 0f
        for (d in -CLUSTER..CLUSTER) {
            val k = (i + d + BINS) % BINS
            w += hist[k]; r += histR[k]; g += histG[k]; b += histB[k]
        }
        return if (w > 0f) floatArrayOf(gam(r / w), gam(g / w), gam(b / w)) else floatArrayOf(0f, 0f, 0f)
    }

    data class Stats(
        val hist: FloatArray, val histR: FloatArray, val histG: FloatArray, val histB: FloatArray,
        val neutralW: Float, val neutralR: Float, val neutralG: Float, val neutralB: Float,
        val meanLuma: Float, val grid: FloatArray,
    )

    companion object {
        const val BINS = 24
        const val CLUSTER = 2
        /** Pixels darker than this (peak channel) carry no reliable hue; they only count toward the key. */
        const val MIN_PIXEL_MAX = 14
        /** Saturation at which a pixel counts fully as colour; below [NEUTRAL_SAT] it is neutral. */
        const val FULL_SAT = 0.45f
        const val NEUTRAL_SAT = 0.10f
        /** Colourful share of the palette needed to show colour (with hysteresis); lower in dark scenes. */
        const val COLOUR_ENTER = 0.22f
        const val COLOUR_EXIT = 0.14f
        const val DARK_COLOUR_ENTER = 0.06f
        const val DARK_COLOUR_EXIT = 0.03f
        /** Mean luminance below which a scene counts as low-key (night, dark interiors). */
        const val DARK_KEY = 0.16f
        /** Mean luminance that maps to full brightness; typical lit daytime film frames sit around 0.35-0.5. */
        const val FULL_KEY = 0.45f
        /** Mean luminance from which the low-key dimming stops. */
        const val LIT_KEY = 0.30f
        /** A rival hue cluster must outweigh the current one by this factor to take over. */
        const val SWITCH_MARGIN = 1.3f
        /** Mean per-channel change of the 3x3 colour grid (0..1) that counts as a cut. */
        const val CUT_DISTANCE = 0.10f
        const val CUT_FADE_S = 0.8f
        const val DARK_WHITE_KELVIN = 2700
        /** Mean luminance of a frame that counts as black (about 5 of 255). */
        const val BLACK_LUMA = 0.02f
        /** Time constant of the fade down on black. */
        const val BLACK_FADE_S = 0.25f
        const val MIN_SAT = 0.15f
        const val DARK_MIN_SAT = 0.35f
        /** Knee of the pixel weight curve: a dark sky (peak 40 of 255) counts 0.14, a lit wall (120) 0.6, a lamp 0.87. */
        const val LIT_WEIGHT = 0.15f

        fun analyse(f: Frame): Stats {
            val hist = FloatArray(BINS); val hr = FloatArray(BINS); val hg = FloatArray(BINS); val hb = FloatArray(BINS)
            var nw = 0f; var nr = 0f; var ng = 0f; var nb = 0f
            var luma = 0.0
            val grid = FloatArray(27)
            val gridN = IntArray(9)
            val w = maxOf(f.width, 1)
            for (idx in f.px.indices) {
                val p = f.px[idx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                luma += 0.2126 * r + 0.7152 * g + 0.0722 * b
                val cell = minOf(2, (idx / w) * 3 / maxOf(f.height, 1)) * 3 + minOf(2, (idx % w) * 3 / w)
                grid[cell * 3] += r.toFloat(); grid[cell * 3 + 1] += g.toFloat(); grid[cell * 3 + 2] += b.toFloat()
                gridN[cell]++
                val mx = maxOf(r, g, b)
                if (mx < MIN_PIXEL_MAX) continue
                val sat = (mx - minOf(r, g, b)).toFloat() / mx
                // by how bright the pixel looks: dim backgrounds count for less than what is lit
                val v = mx / 255f
                val weight = v * v / (v * v + LIT_WEIGHT)
                val lr = LIN[r]; val lg = LIN[g]; val lb = LIN[b]
                val colourPart = ((sat - NEUTRAL_SAT) / (FULL_SAT - NEUTRAL_SAT)).coerceIn(0f, 1f)
                val cw = weight * colourPart
                val nwp = weight - cw
                if (cw > 0f) {
                    val bin = (hueOf(r, g, b) * BINS).toInt().coerceIn(0, BINS - 1)
                    hist[bin] += cw; hr[bin] += cw * lr; hg[bin] += cw * lg; hb[bin] += cw * lb
                }
                nw += nwp; nr += nwp * lr; ng += nwp * lg; nb += nwp * lb
            }
            for (c in 0 until 9) {
                val n = maxOf(gridN[c], 1) * 255f
                grid[c * 3] /= n; grid[c * 3 + 1] /= n; grid[c * 3 + 2] /= n
            }
            val total = maxOf(f.px.size, 1)
            return Stats(hist, hr, hg, hb, nw, nr, ng, nb, (luma / total / 255.0).toFloat(), grid)
        }

        fun gridDistance(a: FloatArray, b: FloatArray): Float {
            var d = 0f
            for (i in a.indices) d += abs(a[i] - b[i])
            return d / a.size
        }

        /** Hue in 0..1. */
        fun hueOf(r: Int, g: Int, b: Int): Float {
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            val d = (mx - mn).toFloat()
            if (d == 0f) return 0f
            val h = when (mx) {
                r -> ((g - b) / d) % 6f
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            }
            return ((h / 6f) % 1f + 1f) % 1f
        }

        /** The faint tint of a neutral pool, or null when it has none worth showing. */
        fun tintOf(r: Float, g: Float, b: Float): Rgb? {
            val mx = maxOf(r, g, b)
            if (mx <= 0f) return null
            val sat = (mx - minOf(r, g, b)) / mx
            return if (sat >= 0.04f) floatArrayOf(r, g, b) else null
        }

        /** Applies the preset's saturation factor (1 = as graded), with a low floor so a tint still reads as colour (higher in the dark). */
        fun satOf(r: Float, g: Float, b: Float): Float { val mx = maxOf(r, g, b); return if (mx <= 0f) 0f else (mx - minOf(r, g, b)) / mx }

        /** How much more saturated than the zone's overall colour the light may be. */
        const val SAT_MARGIN = 0.12f

        fun vivid(c: Rgb, boost: Float, dark: Boolean, cap: Float = 1f): Rgb {
            val mx = maxOf(c[0], c[1], c[2])
            if (mx <= 0f) return floatArrayOf(255f, 255f, 255f)
            val mn = minOf(c[0], c[1], c[2])
            val sat = (mx - mn) / mx
            // never more saturated than the screen looks (times the preset's factor): a near-grey stays near white
            val target = (sat * boost).coerceIn(0f, cap.coerceIn(0f, 1f))
            val h = hueOf(c[0].roundToInt(), c[1].roundToInt(), c[2].roundToInt())
            val out = ColorMath.hsvToRgb(h, target, 1f)
            return floatArrayOf(out[0] * 255f, out[1] * 255f, out[2] * 255f)
        }

        /** Brightness multiplier for low-key scenes: 1 from [LIT_KEY] up, falling steeply to 0.08 for the darkest. */
        fun keyFactor(key: Float): Float {
            val t = ((key - 0.02f) / (LIT_KEY - 0.02f)).coerceIn(0f, 1f)
            return 0.08f + 0.92f * t * t
        }

        private fun lin(c: Float): Float { val v = c / 255f; return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f) }
        private fun gam(v: Float): Float { val c = v.coerceIn(0f, 1f); return 255f * (if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f) }

        /** sRGB value to linear light (0..1); light mixes linearly, so averages are taken in this space. */
        private val LIN = FloatArray(256) { lin(it.toFloat()) }

        /**
         * A screen colour at full brightness (largest channel 255), still as the screen codes it. How a bulb's LEDs
         * must be driven to show it is the bulb's business: see [BulbResponse], applied where commands are sent.
         */
        fun toBulb(c: Rgb): Rgb {
            val r = c[0]; val g = c[1]; val b = c[2]
            val mx = maxOf(r, g, b)
            if (mx <= 0f) return floatArrayOf(255f, 255f, 255f)
            return floatArrayOf(r / mx * 255f, g / mx * 255f, b / mx * 255f)
        }

        /** sRGB 0..255 to OKLab. */
        fun toLab(c: Rgb): FloatArray {
            val r = lin(c[0]); val g = lin(c[1]); val b = lin(c[2])
            val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
            val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
            val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
            return floatArrayOf(
                0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
                1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
                0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s,
            )
        }

        /** OKLab to sRGB 0..255. */
        fun fromLab(lab: FloatArray): Rgb {
            val l = lab[0] + 0.3963377774f * lab[1] + 0.2158037573f * lab[2]
            val m = lab[0] - 0.1055613458f * lab[1] - 0.0638541728f * lab[2]
            val s = lab[0] - 0.0894841775f * lab[1] - 1.2914855480f * lab[2]
            val l3 = l * l * l; val m3 = m * m * m; val s3 = s * s * s
            return floatArrayOf(
                gam(4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3),
                gam(-1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3),
                gam(-0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3),
            )
        }
    }
}

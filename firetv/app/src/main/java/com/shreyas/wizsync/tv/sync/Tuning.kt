package com.shreyas.wizsync.tv.sync

/**
 * The part of the picture a bulb follows: a rectangle in screen fractions (0..1), left/top/right/bottom. Picked on
 * the screen map; the named zones below are the old list entries and read old settings. Stored as an id string,
 * the same format app/color.py reads ("full", "left", ... or "rect:x0,y0,x1,y1").
 */
data class Zone(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    val isFull: Boolean get() = x0 <= 0f && y0 <= 0f && x1 >= 1f && y1 >= 1f

    val id: String get() = NAMED.entries.firstOrNull { it.value == this }?.key
        ?: "rect:" + listOf(x0, y0, x1, y1).joinToString(",") { "%.4f".format(java.util.Locale.ROOT, it).trimEnd('0').trimEnd('.') }

    /** Where on the screen, in words: "Whole screen", "Top left", "Centre", "Left half", ... */
    val label: String get() {
        if (isFull) return "Whole screen"
        LABELS[id]?.let { return it }
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2
        val col = when { cx < 0.4f -> "left"; cx > 0.6f -> "right"; else -> "" }
        val row = when { cy < 0.4f -> "Top"; cy > 0.6f -> "Bottom"; else -> "" }
        return when {
            row.isEmpty() && col.isEmpty() -> "Centre"
            row.isEmpty() -> col.replaceFirstChar { it.uppercase() }
            col.isEmpty() -> row
            else -> "$row $col"
        }
    }

    /** Short form shown on a bulb tile; empty for the whole screen. */
    val short: String get() = if (isFull) "" else label.removeSuffix(" half")

    /** The same size moved by (dx, dy), kept inside the screen. */
    fun moved(dx: Float, dy: Float): Zone {
        val w = x1 - x0; val h = y1 - y0
        val nx = snap((x0 + dx).coerceIn(0f, 1f - w)); val ny = snap((y0 + dy).coerceIn(0f, 1f - h))
        return Zone(nx, ny, snap(nx + w), snap(ny + h))
    }

    /** The same centre with a new size (fractions of the screen), kept inside the screen. */
    fun resized(w: Float, h: Float): Zone {
        if (w >= 1f && h >= 1f) return FULL
        val cx = if (isFull) 0.5f else (x0 + x1) / 2; val cy = if (isFull) 0.5f else (y0 + y1) / 2
        val nx = snap((cx - w / 2).coerceIn(0f, 1f - w)); val ny = snap((cy - h / 2).coerceIn(0f, 1f - h))
        return Zone(nx, ny, snap(nx + w), snap(ny + h))
    }

    companion object {
        /** Positions land on a 1/48 grid so repeated moves don't drift. */
        private fun snap(v: Float) = Math.round(v * 48f) / 48f

        val FULL = Zone(0f, 0f, 1f, 1f)
        val LEFT = Zone(0f, 0f, 0.5f, 1f)
        val RIGHT = Zone(0.5f, 0f, 1f, 1f)
        val TOP = Zone(0f, 0f, 1f, 0.5f)
        val BOTTOM = Zone(0f, 0.5f, 1f, 1f)
        val CENTER = Zone(0.25f, 0.25f, 0.75f, 0.75f)
        val TOP_LEFT = Zone(0f, 0f, 0.5f, 0.5f)
        val TOP_RIGHT = Zone(0.5f, 0f, 1f, 0.5f)
        val BOTTOM_LEFT = Zone(0f, 0.5f, 0.5f, 1f)
        val BOTTOM_RIGHT = Zone(0.5f, 0.5f, 1f, 1f)

        private val NAMED = linkedMapOf(
            "full" to FULL, "left" to LEFT, "right" to RIGHT, "top" to TOP, "bottom" to BOTTOM, "center" to CENTER,
            "top_left" to TOP_LEFT, "top_right" to TOP_RIGHT, "bottom_left" to BOTTOM_LEFT, "bottom_right" to BOTTOM_RIGHT,
        )
        private val LABELS = mapOf(
            "left" to "Left half", "right" to "Right half", "top" to "Top half", "bottom" to "Bottom half",
            "center" to "Centre", "top_left" to "Top left", "top_right" to "Top right",
            "bottom_left" to "Bottom left", "bottom_right" to "Bottom right",
        )

        fun byId(id: String?): Zone {
            NAMED[id]?.let { return it }
            if (id != null && id.startsWith("rect:")) {
                val v = id.removePrefix("rect:").split(",").mapNotNull { it.trim().toFloatOrNull() }
                if (v.size == 4) {
                    val (a, b, c, d) = v.map { snap(it.coerceIn(0f, 1f)) }
                    if (c - a >= 0.05f && d - b >= 0.05f) return Zone(a, b, c, d)
                }
            }
            return FULL
        }
    }
}

/**
 * One knob that makes any preset calmer or punchier, like the intensity levels of other sync products.
 * MODERATE leaves the preset exactly as designed.
 */
enum class Intensity(val id: String, val label: String) {
    SUBTLE("subtle", "Subtle"),
    MODERATE("moderate", "Moderate"),
    HIGH("high", "High"),
    EXTREME("extreme", "Extreme"),
    ;

    fun next(): Intensity = entries[(ordinal + 1) % entries.size]

    /** Applies this level to [p]: smoothing moves toward slow (SUBTLE) or instant (EXTREME), saturation scales likewise. */
    fun apply(p: Preset): Preset {
        val (smoothing, satGain) = when (this) {
            SUBTLE -> p.smoothing + (0.9f - p.smoothing).coerceAtLeast(0f) * 0.5f to 0.5f
            MODERATE -> p.smoothing to 1f
            HIGH -> p.smoothing * 0.5f to 1.4f
            EXTREME -> 0f to 2f
        }
        val saturation = (1f + (p.saturation - 1f) * satGain).coerceIn(1f, 3f)
        return p.copy(smoothing = smoothing.coerceIn(0f, 0.95f), saturation = saturation)
    }

    companion object {
        val DEFAULT = MODERATE
        fun byId(id: String?): Intensity = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** What the bulbs do when the user presses Stop (or the sleep timer ends). */
enum class StopAction(val id: String, val label: String) {
    WARM("warm", "Warm white"),
    OFF("off", "Turn off"),
    LEAVE("leave", "Leave as they are"),
    ;

    companion object {
        val DEFAULT = WARM
        fun byId(id: String?): StopAction = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/**
 * What the bulbs show while the picture is black for more than a second, which is what protected apps
 * (most subscription streaming) look like to screen capture.
 */
enum class BlackAction(val id: String, val label: String, val fixed: BulbCommand?) {
    WARM("warm", "Warm white", WARM_WHITE),
    DRIFT("drift", "Slow colour drift", null),
    BLUE("blue", "Soft blue", BulbCommand(90, 140, 255, 45)),
    PURPLE("purple", "Soft purple", BulbCommand(170, 90, 255, 45)),
    HOLD("hold", "Keep the last colour", null),
    ;

    companion object {
        val DEFAULT = WARM
        fun byId(id: String?): BlackAction = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/**
 * Advanced overrides from the settings screen. A null field means "use the preset (after intensity)".
 * The option lists are what the D-pad cycles through; null is the "Preset" entry.
 */
data class Tuning(
    val smoothing: Float? = null,
    val saturation: Float? = null,
    val leadMs: Int? = null,
    val rate: Float? = null,
) {
    fun apply(p: Preset): Preset = p.copy(
        smoothing = smoothing ?: p.smoothing,
        saturation = saturation ?: p.saturation,
        leadMs = leadMs ?: p.leadMs,
        rate = rate ?: p.rate,
    )

    companion object {
        val SMOOTHING: List<Float?> = listOf(null, 0f, 0.1f, 0.25f, 0.45f, 0.65f, 0.85f)
        val SATURATION: List<Float?> = listOf(null, 1f, 1.3f, 1.6f, 2f, 2.5f)
        val LEAD_MS: List<Int?> = listOf(null, 0, 50, 100, 150, 200)
        val RATE: List<Float?> = listOf(null, 10f, 20f, 30f)

        /** The entry after [current] in [options], wrapping around. */
        fun <T> next(options: List<T>, current: T): T = options[(options.indexOf(current) + 1) % options.size]
    }
}

/** Drift colour at [nowNs]: a slow hue cycle (one turn a minute) at a gentle saturation and level. */
fun driftColour(nowNs: Long): BulbCommand {
    val hue = ((nowNs / 1_000_000L) % DRIFT_PERIOD_MS).toFloat() / DRIFT_PERIOD_MS
    val rgb = ColorMath.hsvToRgb(hue, 0.65f, 1f)
    return BulbCommand(
        (rgb[0] * 255f).toInt(),
        (rgb[1] * 255f).toInt(),
        (rgb[2] * 255f).toInt(),
        45,
    )
}

private const val DRIFT_PERIOD_MS = 60_000L

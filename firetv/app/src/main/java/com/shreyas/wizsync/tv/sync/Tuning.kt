package com.shreyas.wizsync.tv.sync

/** The part of the picture a bulb follows. Port of ZONES / zone_crop in app/color.py. */
enum class Zone(val id: String, val label: String) {
    FULL("full", "Whole screen"),
    LEFT("left", "Left half"),
    RIGHT("right", "Right half"),
    TOP("top", "Top half"),
    BOTTOM("bottom", "Bottom half"),
    CENTER("center", "Centre"),
    TOP_LEFT("top_left", "Top left"),
    TOP_RIGHT("top_right", "Top right"),
    BOTTOM_LEFT("bottom_left", "Bottom left"),
    BOTTOM_RIGHT("bottom_right", "Bottom right"),
    ;

    /** Short form shown on a bulb tile; empty for the whole screen. Corners keep both words. */
    val short: String get() = when {
        this == FULL -> ""
        id.contains('_') -> label
        else -> label.substringBefore(' ')
    }

    companion object {
        fun byId(id: String?): Zone = entries.firstOrNull { it.id == id } ?: FULL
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

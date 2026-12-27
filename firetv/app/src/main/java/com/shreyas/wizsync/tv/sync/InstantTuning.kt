package com.shreyas.wizsync.tv.sync

/**
 * Settings of the Instant preset's fast path, kept in one place. Debug builds can override them from a `files/instant`
 * file ("frame=1 rate=60 gap=40 lead=0 tuya=std") to compare variants on the real setup without reinstalling.
 */
object InstantTuning {
    /** Work on each frame as it arrives instead of on the preset's fixed timer. */
    @Volatile var frameDriven = true
    /** Most frames a second Instant handles (the Stick composes at most 60). */
    @Volatile var maxRate = 60
    /** Shortest gap between two commands to one Tuya bulb. */
    @Volatile var tuyaGapMs = 40L
    /** Prediction ahead of the picture, as Preset.leadMs. */
    @Volatile var leadMs = 0
    /** Tuya colour payload: std = DPs 20+21+24 each time, min = DP 24 alone once in colour mode, jump = DP 28 direct output. */
    @Volatile var tuyaMode = "jump"

    /**
     * Instant's colour dead-band (RGB distance on the normalised colour; other presets use 2). Film grain moves the
     * frame average by a few steps, which at 60 frames a second would otherwise re-send near-identical colours.
     */
    const val DEAD_BAND = 6f

    fun parse(text: String) {
        for (kv in text.trim().split(Regex("\\s+"))) {
            val (k, v) = kv.split('=', limit = 2).takeIf { it.size == 2 } ?: continue
            when (k) {
                "frame" -> frameDriven = v == "1"
                "rate" -> v.toIntOrNull()?.let { maxRate = it.coerceIn(5, 60) }
                "gap" -> v.toLongOrNull()?.let { tuyaGapMs = it.coerceIn(0, 200) }
                "lead" -> v.toIntOrNull()?.let { leadMs = it.coerceIn(0, 300) }
                "tuya" -> if (v in setOf("std", "min", "jump")) tuyaMode = v
            }
        }
    }

    override fun toString() = "frame=${if (frameDriven) 1 else 0} rate=$maxRate gap=$tuyaGapMs lead=$leadMs tuya=$tuyaMode"
}

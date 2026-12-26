package com.shreyas.wizsync.tv.sync

/**
 * Some Fire TV Sticks (seen on the 4K Max, AFTKA, Fire OS 7) hand screen capture the *video* layer with red and blue
 * swapped, while menus and app screens come through right. The TV itself shows the right colours, so without a fix
 * a red stage lights the room blue.
 *
 * Whether a Stick does this is found by a self-test (the app plays a red clip and looks at what it captures), stored
 * per Fire OS build. When it does, frames are corrected while video is likely on screen: while audio plays and for
 * [HOLD_NS] after it stops (a paused film is still video). [ON] corrects every frame, [OFF] never.
 */
enum class VideoFix(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    ON("on", "Always"),
    OFF("off", "Off"),
    ;

    fun next(): VideoFix = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = AUTO
        fun byId(id: String?): VideoFix = entries.firstOrNull { it.id == id } ?: DEFAULT
        const val HOLD_NS = 10L * 60 * 1_000_000_000L
    }
}

/** Decides per frame whether to swap red and blue back. [audioActive] is polled by the caller (AudioManager). */
class VideoSwapGate(private val audioActive: () -> Boolean) {
    private var lastAudioNs = Long.MIN_VALUE

    fun shouldSwap(mode: VideoFix, deviceSwaps: Boolean?, nowNs: Long): Boolean = when (mode) {
        VideoFix.OFF -> false
        VideoFix.ON -> true
        VideoFix.AUTO -> {
            if (deviceSwaps != true) false else {
                if (audioActive()) lastAudioNs = nowNs
                lastAudioNs != Long.MIN_VALUE && nowNs - lastAudioNs <= VideoFix.HOLD_NS
            }
        }
    }

    companion object {
        /** The same frame with red and blue exchanged, into [into] (may be the frame's own array). */
        fun swapped(f: Frame, into: IntArray = IntArray(f.px.size)): Frame {
            for (i in f.px.indices) {
                val p = f.px[i]
                into[i] = (p and 0x00FF00) or ((p shr 16) and 0xFF) or ((p and 0xFF) shl 16)
            }
            return Frame(f.width, f.height, into)
        }
    }
}

object VideoProbe {
    /** Models where the swap was measured; the self-test result for the build wins over this list. */
    private val KNOWN = setOf("AFTKA")

    fun knownToSwap(model: String): Boolean? = if (model in KNOWN) true else null
}

/** Reads the self-test: the red clip captured as blue means this build swaps; null when the capture is unclear. */
fun VideoProbe.decide(avg: Rgb): Boolean? {
    val r = avg[0]; val b = avg[2]
    return when {
        b > 150f && b > 2.5f * r -> true
        r > 150f && r > 2.5f * b -> false
        else -> null
    }
}

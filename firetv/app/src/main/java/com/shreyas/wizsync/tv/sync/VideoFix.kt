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
    private var silentGrid: FloatArray? = null // the picture when the sound stopped
    private var menu = false                    // the picture changed while silent: the player was left

    /**
     * AUTO: swap while sound plays. When it stops, keep swapping while the picture stays as it was (a paused film),
     * for up to [VideoFix.HOLD_NS]; as soon as the picture changes with no sound, the player was left for a menu or
     * the home screen, which are captured right, so stop until sound plays again.
     */
    fun shouldSwap(mode: VideoFix, deviceSwaps: Boolean?, nowNs: Long, frame: Frame? = null): Boolean = when (mode) {
        VideoFix.OFF -> false
        VideoFix.ON -> true
        VideoFix.AUTO -> {
            if (deviceSwaps != true) false else if (audioActive()) {
                lastAudioNs = nowNs; silentGrid = null; menu = false; true
            } else if (lastAudioNs == Long.MIN_VALUE || menu || nowNs - lastAudioNs > VideoFix.HOLD_NS) {
                false
            } else {
                if (frame != null && nowNs - lastAudioNs > SETTLE_NS) {
                    val g = grid(frame)
                    val ref = silentGrid
                    if (ref == null) silentGrid = g
                    else if (diff(ref, g) > CHANGE) menu = true
                }
                !menu
            }
        }
    }

    private fun grid(f: Frame): FloatArray {
        val out = FloatArray(GW * GH * 3); val n = IntArray(GW * GH)
        for (y in 0 until f.height) for (x in 0 until f.width) {
            val c = (y * GH / f.height) * GW + x * GW / f.width
            val p = f.px[y * f.width + x]
            out[c * 3] += ((p shr 16) and 0xFF).toFloat(); out[c * 3 + 1] += ((p shr 8) and 0xFF).toFloat(); out[c * 3 + 2] += (p and 0xFF).toFloat()
            n[c]++
        }
        for (i in out.indices) out[i] /= maxOf(1, n[i / 3])
        return out
    }

    private fun diff(a: FloatArray, b: FloatArray): Float { var s = 0f; for (i in a.indices) s += kotlin.math.abs(a[i] - b[i]); return s / a.size }

    companion object {
        /** The same frame with red and blue exchanged, into [into] (may be the frame's own array). */
        fun swapped(f: Frame, into: IntArray = IntArray(f.px.size)): Frame {
            for (i in f.px.indices) {
                val p = f.px[i]
                into[i] = (p and 0x00FF00) or ((p shr 16) and 0xFF) or ((p and 0xFF) shl 16)
            }
            return Frame(f.width, f.height, into, f.shownNs, f.arrivedNs)
        }
        private const val GW = 8; private const val GH = 4
        private const val SETTLE_NS = 1_500_000_000L // let the last video frame settle after the sound stops
        private const val CHANGE = 12f               // mean channel change (0..255) that means a different picture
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

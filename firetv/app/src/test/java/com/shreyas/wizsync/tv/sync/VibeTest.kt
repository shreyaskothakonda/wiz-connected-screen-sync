package com.shreyas.wizsync.tv.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A frame made of colour bands: each pair is (fraction of the pixels, 0xRRGGBB). */
private fun mix(vararg bands: Pair<Float, Int>): Frame {
    val w = 40
    val h = 20
    val px = IntArray(w * h)
    var i = 0
    for ((frac, c) in bands) {
        val n = (frac * px.size).toInt()
        repeat(n) { if (i < px.size) px[i++] = c }
    }
    while (i < px.size) px[i] = bands.last().second.also { i++ }
    return Frame(w, h, px)
}

private class FakeClock(var ns: Long = 1_000_000_000L) { fun tick(ms: Long) { ns += ms * 1_000_000L } }

/** Feeds [frame] for [seconds] at 20 fps and returns every command. */
private fun feed(t: VibeTracker, clock: FakeClock, frame: Frame, seconds: Float, preset: Preset = Presets.MOVIE): List<BulbCommand> =
    (0 until (seconds * 20).toInt()).map { clock.tick(50); t.step(frame, preset, 100) }

private fun hue(c: BulbCommand) = VibeTracker.hueOf(c.r, c.g, c.b) * 360f

class VibeTest {
    private val nightStreet = mix(0.92f to 0x0A1C22, 0.05f to 0x14303A, 0.03f to 0xFFBE6E) // dark teal + a few lamps
    private val tealOrangeDay = mix(0.6f to 0x286E78, 0.4f to 0xC88C6E)
    private val overcast = mix(0.5f to 0xB4B6B9, 0.5f to 0x9A9C9E)

    @Test fun `night scene is a dim colour from its tint, never white`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, nightStreet, 3f).last()
        assertFalse("night should not be white: $last", last.isWhite)
        assertTrue("night should be teal/blue, got hue ${hue(last)}", hue(last) in 160f..240f)
        assertTrue("night should be dim even with the floor at 100: $last", last.dimming <= 25)
    }

    @Test fun `graded film day shows its largest hue family`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, tealOrangeDay, 3f).last()
        assertFalse(last.isWhite)
        assertTrue("expected teal, got hue ${hue(last)}", hue(last) in 160f..210f)
    }

    @Test fun `bright neutral scene is real white`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, overcast, 2f).last()
        assertTrue(last.isWhite)
        assertTrue(last.dimming > 50)
    }

    @Test fun `dark black and white scene is dim warm white`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, mix(0.7f to 0x1E1E1E, 0.3f to 0x3C3C3C), 2f).last()
        assertTrue(last.isWhite)
        assertEquals(VibeTracker.DARK_WHITE_KELVIN, last.kelvin)
        assertTrue(last.dimming < 25)
    }

    @Test fun `a hard cut fades instead of snapping`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val red = mix(1f to 0xB4281E)
        val blue = mix(1f to 0x1E3CB4)
        feed(t, clock, red, 3f)
        clock.tick(50)
        val firstAfterCut = t.step(blue, Presets.MOVIE, 100)
        assertTrue(t.inCut)
        assertTrue("first frame after the cut should still be mostly red: $firstAfterCut", firstAfterCut.r > firstAfterCut.b)
        val later = feed(t, clock, blue, 3f).last()
        assertTrue("should have reached blue: $later", later.b > later.r && hue(later) in 200f..260f)
    }

    @Test fun `alternating dialogue shots keep one hue`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val shotA = mix(0.7f to 0x23606C, 0.3f to 0xC08868) // teal room, face
        val shotB = mix(0.55f to 0x23606C, 0.45f to 0xB88060) // closer on the other face
        val out = ArrayList<BulbCommand>()
        repeat(8) { out += feed(t, clock, if (it % 2 == 0) shotA else shotB, 0.6f) }
        for (c in out.drop(20)) assertTrue("hue flipped: ${hue(c)} $c", hue(c) in 160f..210f)
    }

    @Test fun `animation stays saturated and follows its colour`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, mix(0.8f to 0x22CC33, 0.2f to 0xFFFFFF), 2f).last()
        assertFalse(last.isWhite)
        assertTrue(hue(last) in 100f..150f)
        assertTrue(last.dimming >= 90)
    }

    @Test fun `movie preset runs the vibe tracker through the pipeline`() {
        val clock = FakeClock()
        val p = Pipeline { clock.ns }
        var last: BulbCommand? = null
        repeat(60) { clock.tick(50); p.step(nightStreet, Presets.MOVIE, 100)?.let { c -> last = c } }
        assertFalse(last!!.isWhite)
    }

    @Test fun `oklab round trip`() {
        val c = floatArrayOf(200f, 120f, 40f)
        val back = VibeTracker.fromLab(VibeTracker.toLab(c))
        for (i in 0..2) assertEquals(c[i], back[i], 0.6f)
    }

    @Test fun `fade to black goes to 1 percent warm white without a bright white flash`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        feed(t, clock, mix(1f to 0xB4281E), 3f)
        val black = feed(t, clock, mix(1f to 0x000000), 3f)
        for (c in black) assertTrue("bright white on the way down: $c", !c.isWhite || c.dimming <= 11)
        val last = black.last()
        assertTrue(last.isWhite)
        assertEquals(1, last.dimming)
        assertEquals(VibeTracker.DARK_WHITE_KELVIN, last.kelvin)
    }

    @Test fun `black and white film fades to 1 percent on black`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        feed(t, clock, mix(0.6f to 0xE6E6E6, 0.4f to 0x808080), 3f) // bright black-and-white scene
        val last = feed(t, clock, mix(1f to 0x020202), 3f).last()
        assertTrue(last.isWhite)
        assertEquals(1, last.dimming)
    }

    @Test fun `red stage under a dark blue sky is red`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, mix(0.6f to 0x141E46, 0.3f to 0xC84D3C, 0.1f to 0xC7CB7D), 3f).last()
        assertFalse(last.isWhite)
        assertTrue("expected the stage's red, got $last", last.r == 255 && last.b < 120 && last.g < 120)
        val sent = BulbResponse.TUYA.drive(last)
        assertTrue("expected red on the bulb, got $sent", sent.r == 255 && sent.g < 100 && sent.b < 25)
    }

    @Test fun `film colour is sent as graded with no boost`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, mix(1f to 0xC87850), 3f).last()
        val want = VibeTracker.toBulb(floatArrayOf(200f, 120f, 80f))
        assertEquals(want[0], last.r.toFloat(), 3f)
        assertEquals(want[1], last.g.toFloat(), 3f)
        assertEquals(want[2], last.b.toFloat(), 3f)
    }

    @Test fun `a dark grey-blue menu stays near white, not blue`() {
        val clock = FakeClock()
        val t = VibeTracker { clock.ns }
        val last = feed(t, clock, mix(1f to 0x1B1F22), 3f).last()
        if (!last.isWhite) {
            val sat = (maxOf(last.r, last.g, last.b) - minOf(last.r, last.g, last.b)) / 255f
            assertTrue("too saturated: $last", sat < 0.25f)
        }
    }

    @Test fun `bulb response keeps white neutral and tames blue`() {
        val w = BulbResponse.TUYA.drive(BulbCommand(255, 255, 255, 100))
        assertEquals(255, w.r); assertEquals(255, w.g); assertTrue("$w", w.b in 140..185)
        val skin = BulbResponse.TUYA.drive(BulbCommand(255, 191, 153, 100))
        assertTrue("$skin", skin.b < 60 && skin.g in 150..190)
        val blue = BulbResponse.TUYA.drive(BulbCommand(0, 0, 255, 50))
        assertEquals(BulbCommand(0, 0, 255, 50), blue)
        val k = BulbCommand(255, 255, 255, 40, kelvin = 4000)
        assertEquals(k, BulbResponse.WIZ.drive(k))
    }
}

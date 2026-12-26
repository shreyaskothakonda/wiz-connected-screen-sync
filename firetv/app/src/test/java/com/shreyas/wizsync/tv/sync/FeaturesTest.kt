package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.BulbType
import com.shreyas.wizsync.tv.store.MapStore
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.store.TuyaFound
import com.shreyas.wizsync.tv.wiz.Discovered
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Left half red, right half blue. */
private fun split(): Frame = Frame(8, 4, IntArray(32) { i -> if (i % 8 < 4) 0xFF0000 else 0x0000FF })

private fun solid(rgb: Int) = Frame(4, 4, IntArray(16) { rgb })

private class Src : FrameSource {
    var frame: Frame? = null
    override fun latest() = frame
}

private class Sink : BulbSink {
    val sent = mutableListOf<Pair<String, BulbCommand>>()
    val states = mutableListOf<Pair<String, Boolean>>()
    override fun send(ip: String, cmd: BulbCommand) { sent += ip to cmd }
    override fun setState(ip: String, on: Boolean) { states += ip to on }
    override fun ping(ip: String) = true
}

private fun setup(vararg ips: String): Triple<SyncEngine, Settings, Pair<Src, Sink>> {
    val s = Settings(MapStore())
    s.upsertFromDiscovery(ips.mapIndexed { i, ip -> Discovered(ip, "mac$i") })
    s.setPreset("party")
    val src = Src()
    val sink = Sink()
    return Triple(SyncEngine(src, sink, s, clock = { 0L }, sleep = {}), s, src to sink)
}

class FeaturesTest {
    @Test fun `bulbs in the left and right zones follow their own half`() {
        val (e, s, io) = setup("1.1.1.1", "1.1.1.2")
        s.setZone("mac0", Zone.LEFT)
        s.setZone("mac1", Zone.RIGHT)
        io.first.frame = split()
        e.tick(0)
        val left = io.second.sent.last { it.first == "1.1.1.1" }.second
        val right = io.second.sent.last { it.first == "1.1.1.2" }.second
        assertEquals(255, left.r); assertEquals(0, left.b)
        assertEquals(255, right.b); assertEquals(0, right.r)
    }

    @Test fun `zone crop keeps the right pixels`() {
        val f = split()
        assertTrue(ColorMath.zoneCrop(f, Zone.LEFT).px.all { it == 0xFF0000 })
        assertTrue(ColorMath.zoneCrop(f, Zone.RIGHT).px.all { it == 0x0000FF })
        assertEquals(4 * 2, ColorMath.zoneCrop(f, Zone.CENTER).px.size)
        assertEquals(8 * 2, ColorMath.zoneCrop(f, Zone.TOP).px.size)
        assertEquals(f, ColorMath.zoneCrop(f, Zone.FULL))
    }

    @Test fun `a spot picked on the screen map round-trips through its id and stays on screen`() {
        val z = Zone.CENTER.resized(1f / 3, 1f / 3).moved(-1f / 12, -1f / 12)
        assertEquals(z, Zone.byId(z.id))
        assertTrue(z.id.startsWith("rect:"))
        assertEquals(Zone.TOP_LEFT, Zone.TOP_RIGHT.moved(-2f, 0f))   // can't leave the screen
        assertEquals("top_left", Zone.TOP_LEFT.id)                    // old names keep their old ids
        assertEquals("Bottom right", Zone.byId("rect:0.6667,0.6667,1,1").label)
        assertEquals("Centre", Zone.CENTER.resized(1f / 3, 1f / 3).label)
        assertEquals(Zone.FULL, Zone.byId("rect:nonsense"))
        val f = Frame(12, 12, IntArray(144) { it })
        assertEquals(16, ColorMath.zoneCrop(f, Zone.byId("rect:0,0,0.3333,0.3333")).px.size)
    }

    @Test fun `corner zones each follow their own quarter`() {
        val w = 8; val h = 4
        val px = IntArray(w * h) { i -> val x = i % w; val y = i / w; (if (y < h / 2) 0x100000 else 0x200000) + (if (x < w / 2) 1 else 2) }
        val f = Frame(w, h, px)
        assertTrue(ColorMath.zoneCrop(f, Zone.TOP_LEFT).px.all { it == 0x100001 })
        assertTrue(ColorMath.zoneCrop(f, Zone.TOP_RIGHT).px.all { it == 0x100002 })
        assertTrue(ColorMath.zoneCrop(f, Zone.BOTTOM_LEFT).px.all { it == 0x200001 })
        assertTrue(ColorMath.zoneCrop(f, Zone.BOTTOM_RIGHT).px.all { it == 0x200002 })
        assertEquals(4 * 2, ColorMath.zoneCrop(f, Zone.TOP_LEFT).px.size)
        assertEquals("Top left", Zone.TOP_LEFT.short)
        assertEquals(Zone.BOTTOM_RIGHT, Zone.byId("bottom_right"))
    }

    @Test fun `intensity moves smoothing and saturation and moderate changes nothing`() {
        val movie = Presets.MOVIE
        assertEquals(movie, Intensity.MODERATE.apply(movie))
        assertTrue(Intensity.SUBTLE.apply(movie).smoothing > movie.smoothing)
        assertEquals(0f, Intensity.EXTREME.apply(movie).smoothing)
        // Movie sends the film's colour as graded (saturation 1), so intensity only changes its smoothing
        assertEquals(1f, Intensity.EXTREME.apply(movie).saturation)
        val gaming = Presets.GAMING
        assertTrue(Intensity.SUBTLE.apply(gaming).saturation < gaming.saturation)
        assertTrue(Intensity.EXTREME.apply(gaming).saturation > gaming.saturation)
        assertTrue(Intensity.EXTREME.apply(Presets.PARTY).saturation <= 3f)
    }

    @Test fun `advanced tuning overrides the preset after intensity`() {
        val s = Settings(MapStore())
        s.setPreset("movie")
        s.setIntensity(Intensity.EXTREME)
        s.setTuning(Tuning(smoothing = 0.65f, rate = 10f))
        val p = s.effectivePreset()
        assertEquals(0.65f, p.smoothing)
        assertEquals(10f, p.rate)
        assertEquals(Intensity.EXTREME.apply(Presets.MOVIE).saturation, p.saturation)
    }

    @Test fun `everything new survives a save and reload`() {
        val store = MapStore()
        val s = Settings(store)
        s.upsertFromDiscovery(listOf(Discovered("1.1.1.1", "aa")))
        s.upsertTuya(listOf(TuyaFound("1.1.1.9", "dev123456", "3.5")))
        s.setZone("aa", Zone.RIGHT)
        s.setGroup("aa", "Living room")
        s.setTuyaKey("dev123456", "0123456789abcdef")
        s.setIntensity(Intensity.SUBTLE)
        s.setTuning(Tuning(saturation = 2f, leadMs = 150))
        s.setStopAction(StopAction.OFF)
        s.setBlackAction(BlackAction.DRIFT)
        s.setStartOnWake(true)
        val r = Settings(store)
        val wiz = r.bulbs.first { it.mac == "aa" }
        assertEquals(Zone.RIGHT, wiz.zone)
        assertEquals("Living room", wiz.group)
        val tuya = r.bulbs.first { it.mac == "dev123456" }
        assertEquals(BulbType.TUYA, tuya.type)
        assertEquals("0123456789abcdef", tuya.tuyaKey)
        assertEquals("3.5", tuya.tuyaVersion)
        assertTrue(tuya.enabled)
        assertEquals(Intensity.SUBTLE, r.intensity)
        assertEquals(Tuning(saturation = 2f, leadMs = 150), r.tuning)
        assertEquals(StopAction.OFF, r.stopAction)
        assertEquals(BlackAction.DRIFT, r.blackAction)
        assertTrue(r.startOnWake)
        assertFalse(tuya.toString().contains("0123456789abcdef"))
    }

    @Test fun `a found Wipro bulb stays unticked and out of sync until it has a key`() {
        val s = Settings(MapStore())
        s.upsertTuya(listOf(TuyaFound("1.1.1.9", "dev1", "3.3")))
        assertTrue(s.bulbs.single().needsKey)
        assertTrue(s.enabledBulbs().isEmpty())
        s.setTuyaKey("dev1", "0123456789abcdef")
        assertEquals(1, s.enabledBulbs().size)
    }

    @Test fun `group toggle ticks all, then unticks all`() {
        val s = Settings(MapStore())
        s.upsertFromDiscovery(listOf(Discovered("1", "a"), Discovered("2", "b"), Discovered("3", "c")))
        s.setGroup("a", "Room"); s.setGroup("b", "Room")
        s.setEnabled("a", false)
        s.toggleGroup("Room")
        assertTrue(s.bulbs.filter { it.group == "Room" }.all { it.enabled })
        s.toggleGroup("Room")
        assertTrue(s.bulbs.filter { it.group == "Room" }.none { it.enabled })
        assertTrue(s.bulbs.first { it.mac == "c" }.enabled)
        assertEquals(listOf("Room"), s.groups())
    }

    private fun goBlack(e: SyncEngine, src: Src, until: Long): Long {
        src.frame = solid(0x0000C8); e.tick(0); src.frame = solid(0x010101)
        var t = 0L
        while (t < until) { t += 50_000_000L; e.tick(t) }
        return t
    }

    @Test fun `colour drift keeps changing while the picture is black`() {
        val (e, s, io) = setup("1.1.1.1")
        s.setBlackAction(BlackAction.DRIFT)
        goBlack(e, io.first, 10_000_000_000L)
        val late = io.second.sent.takeLast(10).map { it.second }
        assertTrue(late.size == 10)
        assertNotEquals(late.first(), late.last())
        assertTrue(late.all { it.dimming == 45 })
    }

    @Test fun `keep the last colour sends nothing once the picture goes black`() {
        val (e, s, io) = setup("1.1.1.1")
        s.setBlackAction(BlackAction.HOLD)
        io.first.frame = solid(0x0000C8); e.tick(0)
        val before = io.second.sent.size
        io.first.frame = solid(0x010101)
        var t = 0L
        // the first five seconds are still "following" a dark picture; after the hold kicks in nothing more is sent
        while (t < 5_200_000_000L) { t += 50_000_000L; e.tick(t) }
        val atPause = io.second.sent.size
        while (t < 8_000_000_000L) { t += 50_000_000L; e.tick(t) }
        assertEquals(atPause, io.second.sent.size)
        assertTrue(atPause >= before)
    }

    @Test fun `a fixed black colour is where the fade ends`() {
        val (e, s, io) = setup("1.1.1.1")
        s.setBlackAction(BlackAction.BLUE)
        goBlack(e, io.first, 7_000_000_000L)
        assertEquals(BlackAction.BLUE.fixed, io.second.sent.last().second)
    }

    @Test fun `stop action off turns bulbs off and leave sends nothing`() {
        val (e, s, io) = setup("1.1.1.1")
        io.first.frame = solid(0xFF0000); e.tick(0)
        s.setStopAction(StopAction.OFF)
        e.applyResting()
        assertEquals("1.1.1.1" to false, io.second.states.last())
        s.setStopAction(StopAction.LEAVE)
        val n = io.second.sent.size
        e.applyResting()
        assertEquals(n, io.second.sent.size)
        s.setStopAction(StopAction.WARM)
        e.applyResting()
        assertEquals(WARM_WHITE, io.second.sent.last().second)
    }

    @Test fun `the loop stops by itself when its stop condition (sleep timer) comes true`() {
        val (e, _, io) = setup("1.1.1.1")
        io.first.frame = solid(0xFF0000)
        var ticks = 0
        e.runLoop { ticks++ >= 3 }
        assertEquals(SyncState.Ready, e.state)
        assertEquals(WARM_WHITE, io.second.sent.last().second)
    }

    @Test fun `drift colour turns once a minute`() {
        assertEquals(driftColour(0), driftColour(60_000_000_000L))
        assertNotEquals(driftColour(0), driftColour(20_000_000_000L))
    }
}

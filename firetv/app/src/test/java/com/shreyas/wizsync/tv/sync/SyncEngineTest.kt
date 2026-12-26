package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.MapStore
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.wiz.Discovered
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun solid(r: Int, g: Int, b: Int): Frame =
    Frame(4, 4, IntArray(16) { (r shl 16) or (g shl 8) or b })

private class FakeSource : FrameSource {
    @Volatile var frame: Frame? = null
    override fun latest() = frame
}

private class FakeSink : BulbSink {
    val sent = mutableListOf<Pair<String, BulbCommand>>()
    val states = mutableListOf<Pair<String, Boolean>>()
    var alive = true
    override fun send(ip: String, cmd: BulbCommand) { sent += ip to cmd }
    override fun setState(ip: String, on: Boolean) { states += ip to on }
    override fun ping(ip: String) = alive
}

private fun engine(src: FakeSource, sink: FakeSink, vararg ips: String): Pair<SyncEngine, Settings> {
    val s = Settings(MapStore())
    s.upsertFromDiscovery(ips.mapIndexed { i, ip -> Discovered(ip, "mac$i") })
    s.setPreset("party")
    var now = 0L
    return SyncEngine(src, sink, s, clock = { now }, sleep = { now += it * 1_000_000 }) to s
}

class SyncEngineTest {
    @Test fun `sends colour to every ticked bulb and switches with the frame`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, s) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        s.setEnabled("mac1", false)
        src.frame = solid(255, 0, 0); e.tick(0); src.frame = solid(0, 0, 255); e.tick(100_000_000)
        assertTrue(sink.sent.all { it.first == "1.1.1.1" })
        assertEquals(255, sink.sent.first().second.r)
        assertEquals(255, sink.sent.last().second.b)
    }

    @Test fun `five seconds of pure black fades to resting and resumes on picture`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 0, 200); e.tick(0); src.frame = solid(2, 2, 2)
        var t = 0L
        while (t < 5_600_000_000) { t += 50_000_000; e.tick(t) }
        assertEquals(SyncState.PausedNoPicture, e.state)
        assertEquals(WARM_WHITE, sink.sent.last().second)
        src.frame = solid(0, 200, 0); e.tick(t + 50_000_000)
        assertTrue(e.state is SyncState.Syncing)
        assertEquals(255, sink.sent.last().second.g)
        assertEquals(0, sink.sent.last().second.r) // hue normalised, level goes via dimming
    }

    @Test fun `fade progresses over half a second towards warm white then sends nothing`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 0, 200); e.tick(0); src.frame = solid(1, 1, 1)
        var t = 0L
        val step = 33_000_000L
        while (e.state !is SyncState.PausedNoPicture) { t += step; e.tick(t) }
        val pausedAt = t
        val before = sink.sent.size
        while (t < pausedAt + 500_000_000L) { t += step; e.tick(t) }
        val fade = sink.sent.drop(before).map { it.second }
        assertTrue(fade.size > 5)
        assertTrue(fade.size <= 16) // at most one per tick over ~15 ticks
        assertEquals(WARM_WHITE, fade.last())
        // monotonic: each step is no further from warm white than the previous one
        fun dist(c: BulbCommand) = kotlin.math.abs(c.r - WARM_WHITE.r) + kotlin.math.abs(c.g - WARM_WHITE.g) +
            kotlin.math.abs(c.b - WARM_WHITE.b) + kotlin.math.abs(c.dimming - WARM_WHITE.dimming)
        fade.zipWithNext().forEach { (x, y) -> assertTrue(dist(y) <= dist(x)) }
        val after = sink.sent.size
        repeat(20) { t += step; e.tick(t) }
        assertEquals(after, sink.sent.size)
    }

    @Test fun `static picture is still pinged every three seconds`() {
        val src = FakeSource(); val sink = FakeSink()
        var pings = 0
        val counting = object : BulbSink by sink {
            override fun ping(ip: String): Boolean { pings++; return true }
        }
        val s = Settings(MapStore())
        s.upsertFromDiscovery(listOf(Discovered("1.1.1.1", "mac0"))); s.setPreset("party")
        val e = SyncEngine(src, counting, s, clock = { 0L }, sleep = {})
        src.frame = solid(200, 0, 0); e.tick(0)
        assertEquals(1, sink.sent.size)
        var t = 0L
        while (t < 3_500_000_000L) { t += 33_000_000L; e.tick(t) }
        // the dead-band stops every new send; only the once-a-second re-send of the same colour goes out (t = 1.0x, 2.0x, 3.0x s)
        assertEquals(4, sink.sent.size)
        assertEquals(1, sink.sent.map { it.second }.toSet().size)
        assertTrue(pings >= 1)
    }

    @Test fun `restore on an unticked bulb sends warm white`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, s) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        s.setEnabled("mac1", false)
        src.frame = solid(255, 0, 0); e.tick(0)
        e.restore("1.1.1.2")
        assertEquals("1.1.1.2" to WARM_WHITE, sink.sent.last())
    }

    @Test fun `restore while paused sends warm white`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 0, 200); e.tick(0); src.frame = solid(1, 1, 1)
        var t = 0L
        while (t < 6_000_000_000L) { t += 33_000_000L; e.tick(t) }
        assertEquals(SyncState.PausedNoPicture, e.state)
        val before = sink.sent.size
        e.restore("1.1.1.1")
        assertEquals(before + 1, sink.sent.size)
        assertEquals("1.1.1.1" to WARM_WHITE, sink.sent.last())
    }

    @Test fun `restore while syncing makes the next tick resend the current colour`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(255, 0, 0); e.tick(0)
        val sent = sink.sent.last().second
        e.restore("1.1.1.1")
        assertEquals(1, sink.sent.size)
        e.tick(50_000_000)
        assertEquals(2, sink.sent.size)
        assertEquals(sent, sink.sent.last().second)
    }

    @Test fun `restore after applyOff turns the bulb off`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        e.applyOff(); e.restore("1.1.1.1")
        assertEquals("1.1.1.1" to false, sink.states.last())
        assertTrue(sink.sent.isEmpty())
    }

    @Test fun `restore after the loop has ended sends warm white`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(255, 0, 0)
        e.muted += "1.1.1.1"                       // Identify in progress: resting on exit skips this bulb
        var n = 0
        e.runLoop(stop = { ++n > 2 })
        assertEquals(SyncState.Ready, e.state)
        e.muted -= "1.1.1.1"
        e.restore("1.1.1.1")
        assertEquals(WARM_WHITE, sink.sent.last().second)
    }

    @Test fun `runLoop publishes Syncing on entry`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        val seen = mutableListOf<SyncState>()
        e.onState = { seen += it }
        var n = 0
        e.runLoop(stop = { ++n > 1 })
        assertTrue(seen.first() is SyncState.Syncing)
        assertEquals(SyncState.Ready, e.state)
    }

    @Test fun `applyResting sends warm white and applyOff sends state false`() {
        val sink = FakeSink(); val (e, _) = engine(FakeSource(), sink, "1.1.1.1")
        e.applyResting(); assertEquals(WARM_WHITE, sink.sent.last().second)
        e.applyOff(); assertEquals("1.1.1.1" to false, sink.states.last())
    }

    @Test fun `health marks a bulb unhealthy after two missed pings and clears on reply`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1"); sink.alive = false
        var t = 0L
        // alternating hues defeat the dead-band (party normalises level into dimming), so every tick sends
        fun run(n: Int) = repeat(n) { i ->
            t += 40_000_000
            src.frame = if (i % 2 == 0) solid(200, 0, 0) else solid(0, 0, 200)
            e.tick(t)
        }
        run(130)
        assertEquals(130, sink.sent.size)
        assertTrue("1.1.1.1" in e.unhealthy)
        sink.alive = true; run(70)
        assertFalse("1.1.1.1" in e.unhealthy)
    }

    @Test fun `unhealthy bulb triggers a re-find at once and then at most every ten seconds`() {
        val src = FakeSource(); val sink = FakeSink(); sink.alive = false
        val s = Settings(MapStore()); s.upsertFromDiscovery(listOf(Discovered("1.1.1.1", "mac0"))); s.setPreset("party")
        val calls = mutableListOf<Long>()
        var t = 0L
        val e = SyncEngine(src, sink, s, clock = { t }, sleep = {}, refind = { calls += t })
        fun run(n: Int) = repeat(n) { i ->
            t += 40_000_000
            src.frame = if (i % 2 == 0) solid(200, 0, 0) else solid(0, 0, 200)
            e.tick(t)
        }
        run(100) // 4 s: not yet two misses (pings ride on every 60th send)
        assertTrue(calls.isEmpty())
        run(30)
        assertEquals(1, calls.size)
        run(200) // 8 s more
        assertEquals(1, calls.size)
        run(100) // past ten seconds since the first
        assertEquals(2, calls.size)
    }

    @Test fun `a bulb that moved gets the sync colour at its new address and the old one gets nothing more`() {
        val src = FakeSource(); val sink = FakeSink(); sink.alive = false
        val s = Settings(MapStore()); s.upsertFromDiscovery(listOf(Discovered("1.1.1.1", "mac0"))); s.setPreset("party")
        var t = 0L
        val e = SyncEngine(src, sink, s, clock = { t }, sleep = {}, refind = { s.updateIp("mac0", "1.1.1.9") })
        repeat(130) { i ->
            t += 40_000_000
            src.frame = if (i % 2 == 0) solid(200, 0, 0) else solid(0, 0, 200)
            e.tick(t)
        }
        val before = sink.sent.size
        sink.alive = true
        src.frame = solid(0, 200, 0); t += 40_000_000; e.tick(t)
        val after = sink.sent.drop(before)
        assertEquals(listOf("1.1.1.9"), after.map { it.first }) // no parting warm white to whoever holds the old address
        assertEquals(255, after.single().second.g)
        assertFalse("1.1.1.1" in e.unhealthy)
        assertFalse("1.1.1.9" in e.unhealthy)
    }

    @Test fun `muted bulb receives nothing`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        e.muted += "1.1.1.2"; src.frame = solid(200, 0, 0); e.tick(0)
        assertTrue(sink.sent.isNotEmpty()); assertTrue(sink.sent.none { it.first == "1.1.1.2" })
    }

    @Test fun `same colour returning after a black pause is resent`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 0, 255); e.tick(0)
        src.frame = solid(2, 2, 2)
        var t = 0L
        while (t < 5_600_000_000) { t += 50_000_000; e.tick(t) }
        assertEquals(SyncState.PausedNoPicture, e.state)
        src.frame = solid(0, 0, 255); e.tick(t + 50_000_000)
        val c = sink.sent.last().second
        assertEquals(Triple(0, 0, 255), Triple(c.r, c.g, c.b))
    }

    @Test fun `unmuted bulb is brought back to the current colour`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        src.frame = solid(255, 0, 0); e.tick(0)
        assertTrue(sink.sent.any { it.first == "1.1.1.2" })
        e.muted += "1.1.1.2"; e.forget("1.1.1.2")
        val before = sink.sent.size
        for (i in 1..4) e.tick(i * 50_000_000L)
        assertTrue(sink.sent.drop(before).none { it.first == "1.1.1.2" })
        e.muted -= "1.1.1.2"; e.tick(300_000_000)
        val c = sink.sent.last { it.first == "1.1.1.2" }.second
        assertEquals(255, c.r); assertEquals(0, c.b)
    }

    @Test fun `applyOff latches so ticks send nothing`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(255, 0, 0); e.tick(0); e.applyOff()
        val sends = sink.sent.size
        src.frame = solid(0, 0, 255)
        for (i in 1..5) e.tick(i * 50_000_000L)
        assertEquals(sends, sink.sent.size)
    }

    @Test fun `runLoop after applyOff does not rest the bulbs`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 200, 0); e.applyOff(); var n = 0
        e.runLoop(stop = { ++n > 3 })
        assertTrue(sink.sent.isEmpty()); assertEquals("1.1.1.1" to false, sink.states.last())
        assertEquals(SyncState.Ready, e.state)
    }

    @Test fun `runLoop stops and applies resting`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1")
        src.frame = solid(0, 200, 0); var n = 0
        e.runLoop(stop = { ++n > 5 })
        assertEquals(WARM_WHITE, sink.sent.last().second); assertEquals(SyncState.Ready, e.state)
    }

    @Test fun `a dark film scene or a short fade to black dims the bulbs instead of resting on warm white`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, s) = engine(src, sink, "1.1.1.1")
        s.setPreset("movie")
        // black and white night: black with a small moon (2 of 100 pixels lit). A 4x4 frame would not do: the
        // black-bar crop would keep only the moon's row and columns and see a bright white picture.
        val px = IntArray(100) { 0x020202 }; px[44] = 0xD8D8D8; px[45] = 0xD8D8D8
        src.frame = Frame(10, 10, px)
        var t = 0L
        while (t < 8_000_000_000L) { t += 50_000_000L; e.tick(t) }
        assertTrue(e.state is SyncState.Syncing)
        assertFalse(sink.sent.any { it.second == WARM_WHITE })
        assertTrue(sink.sent.last().second.dimming <= 20)

        // three seconds of pure black between scenes: still following, so the bulbs go nearly off
        src.frame = solid(0, 0, 0)
        val end = t + 3_000_000_000L
        while (t < end) { t += 50_000_000L; e.tick(t) }
        assertTrue(e.state is SyncState.Syncing)
        assertFalse(sink.sent.any { it.second == WARM_WHITE })
        assertTrue(sink.sent.last().second.dimming <= 5)
    }

    @Test fun `no picture means almost every pixel is black`() {
        assertTrue(ColorMath.isNoPicture(solid(0, 0, 0)))
        assertTrue(ColorMath.isNoPicture(solid(5, 5, 5)))
        assertFalse(ColorMath.isNoPicture(solid(20, 20, 20)))
        val px = IntArray(16) { 0 }; px[3] = 0xFFFFFF
        assertFalse(ColorMath.isNoPicture(Frame(4, 4, px))) // one lit pixel in 16 is a picture
    }

    @Test fun `a still picture is sent once and then re-sent every second`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        src.frame = solid(200, 0, 0)
        var t = 0L
        while (t <= 3_050_000_000L) { e.tick(t); t += 50_000_000L }
        for (ip in listOf("1.1.1.1", "1.1.1.2")) {
            val sends = sink.sent.filter { it.first == ip }
            assertEquals("sends to $ip", 4, sends.size) // at 0, 1, 2 and 3 s
            assertEquals(1, sends.map { it.second }.toSet().size)
        }
    }

    @Test fun `a muted bulb gets no re-sends`() {
        val src = FakeSource(); val sink = FakeSink(); val (e, _) = engine(src, sink, "1.1.1.1", "1.1.1.2")
        e.muted += "1.1.1.2"; src.frame = solid(0, 0, 200)
        var t = 0L
        while (t <= 3_050_000_000L) { e.tick(t); t += 50_000_000L }
        assertTrue(sink.sent.none { it.first == "1.1.1.2" })
        assertEquals(4, sink.sent.count { it.first == "1.1.1.1" })
    }
}

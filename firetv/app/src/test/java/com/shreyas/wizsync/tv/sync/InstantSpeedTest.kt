package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.MapStore
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.tuya.TuyaProtocol
import com.shreyas.wizsync.tv.wiz.Discovered
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private fun solidFrame(r: Int, g: Int, b: Int, w: Int = 16, h: Int = 9): Frame = Frame(w, h, IntArray(w * h) { (r shl 16) or (g shl 8) or b })

private class ISrc : FrameSource {
    var frames = ArrayDeque<Frame>()
    var current: Frame? = null
    var waits = 0
    override fun latest() = current
    override fun awaitNewer(after: Frame?, timeoutMs: Long): Frame? {
        waits++
        frames.removeFirstOrNull()?.let { current = it }
        return current
    }
}

private class ISink : BulbSink {
    val sent = mutableListOf<Pair<String, BulbCommand>>()
    var fast: Boolean? = null
    override fun send(ip: String, cmd: BulbCommand) { sent += ip to cmd }
    override fun setState(ip: String, on: Boolean) {}
    override fun ping(ip: String) = true
    override fun setFast(fast: Boolean) { this.fast = fast }
}

private fun settings(preset: String, vararg ips: String) = Settings(MapStore()).apply {
    upsertFromDiscovery(ips.mapIndexed { i, ip -> Discovered(ip, "mac$i") })
    setPreset(preset)
}

class InstantSpeedTest {
    @After fun reset() { InstantTuning.parse("frame=1 rate=60 gap=40 lead=0 tuya=jump") }

    @Test fun `instant handles every new frame as it arrives, not on a timer`() {
        val src = ISrc(); val sink = ISink(); val s = settings("instant", "1.1.1.1")
        repeat(6) { i -> src.frames.addLast(solidFrame(if (i % 2 == 0) 255 else 0, if (i % 2 == 0) 0 else 255, 0)) }
        var now = 0L; var slept = 0L
        val e = SyncEngine(src, sink, s, clock = { now }, sleep = { slept += it; now += it * 1_000_000 })
        var loops = 0
        e.runLoop { loops++ >= 6 }
        assertEquals(true, sink.fast)
        assertEquals(6, src.waits)
        // one command per frame, alternating, with no colour skipped
        val cols = sink.sent.filter { it.second.kelvin == 0 }.map { if (it.second.r > it.second.g) 'R' else 'G' }
        assertTrue(cols.joinToString(""), cols.take(6).joinToString("") == "RGRGRG")
        // the only sleep is the 60/s cap, never a 33 ms timer period
        assertTrue("slept $slept ms", slept <= 6 * 1000L / InstantTuning.maxRate)
    }

    @Test fun `other presets keep their fixed timer and default pacing`() {
        for (id in listOf("movie", "gaming", "ambient", "party")) {
            val src = ISrc(); src.current = solidFrame(200, 30, 30); val sink = ISink(); val s = settings(id, "1.1.1.1")
            var now = 0L; val sleeps = mutableListOf<Long>()
            val e = SyncEngine(src, sink, s, clock = { now }, sleep = { sleeps += it; now += it * 1_000_000 })
            var loops = 0
            e.runLoop { loops++ >= 3 }
            assertEquals(id, 0, src.waits)
            assertEquals(id, false, sink.fast ?: false)
            assertEquals(id, (1000f / Presets.byId(id).rate).toLong(), sleeps.first())
        }
    }

    @Test fun `instant tuning does not change what the other presets send`() {
        val rnd = Random(7)
        val frames = List(120) { i ->
            val base = if (i / 20 % 2 == 0) intArrayOf(220, 40, 30) else intArrayOf(20, 60, 200)
            Frame(16, 9, IntArray(144) {
                val n = rnd.nextInt(-12, 13)
                ((base[0] + n).coerceIn(0, 255) shl 16) or ((base[1] + n).coerceIn(0, 255) shl 8) or (base[2] + n).coerceIn(0, 255)
            })
        }
        fun run(id: String): List<Pair<String, BulbCommand>> {
            val src = ISrc(); val sink = ISink(); val s = settings(id, "1.1.1.1", "1.1.1.2")
            var now = 0L
            val e = SyncEngine(src, sink, s, clock = { now }, sleep = {})
            for (f in frames) { src.current = f; now += 50_000_000; e.tick(now) }
            return sink.sent
        }
        for (id in listOf("movie", "gaming", "ambient", "party")) {
            InstantTuning.parse("frame=1 rate=60 gap=40 lead=0 tuya=jump")
            val a = run(id)
            InstantTuning.parse("frame=0 rate=10 gap=0 lead=300 tuya=min")
            val b = run(id)
            assertEquals(id, a, b)
        }
    }

    @Test fun `instant reaches the new colour on the first frame after a hard cut`() {
        val src = ISrc(); val sink = ISink(); val s = settings("instant", "1.1.1.1")
        var now = 0L
        val e = SyncEngine(src, sink, s, clock = { now }, sleep = {})
        repeat(30) { src.current = solidFrame(230, 20, 20); now += 16_683_000; e.tick(now) }
        src.current = solidFrame(20, 40, 230); now += 16_683_000; e.tick(now)
        val c = sink.sent.last().second
        assertTrue("$c", c.b == 255 && c.r < 40) // 100% of the new colour after one frame (time to 50% and 90%: one frame)
    }

    @Test fun `instant stays steady on a still scene with sensor noise`() {
        val src = ISrc(); val sink = ISink(); val s = settings("instant", "1.1.1.1")
        var now = 0L
        val e = SyncEngine(src, sink, s, clock = { now }, sleep = {})
        val rnd = Random(3)
        repeat(600) { // 10 s at 60/s of a still shot with film grain (each pixel +-12) and a +-1 level drift
            val d = rnd.nextInt(-1, 2)
            src.current = Frame(32, 18, IntArray(32 * 18) {
                val n = rnd.nextInt(-12, 13) + d
                ((180 + n) shl 16) or ((120 + n) shl 8) or (60 + n)
            })
            now += 16_683_000; e.tick(now)
        }
        // one colour at the start, then only the once-a-second re-send of the same colour
        assertTrue("sent ${sink.sent.size}", sink.sent.size <= 12)
        assertEquals(1, sink.sent.map { it.second }.distinct().size)
    }

    @Test fun `tuning file parses and ignores junk`() {
        InstantTuning.parse("frame=0 rate=120 gap=15 lead=50 tuya=std bogus x=1")
        assertEquals(false, InstantTuning.frameDriven)
        assertEquals(60, InstantTuning.maxRate)
        assertEquals(15L, InstantTuning.tuyaGapMs)
        assertEquals(50, InstantTuning.leadMs)
        assertEquals("std", InstantTuning.tuyaMode)
        InstantTuning.parse("tuya=nope")
        assertEquals("std", InstantTuning.tuyaMode)
    }

    @Test fun `tuya fast payloads`() {
        assertEquals("""{"24":"000003e803e8"}""", TuyaProtocol.colourOnlyDps(255, 0, 0, 100))
        assertEquals("""{"28":"0000003e803e800000000"}""", TuyaProtocol.colourJumpDps(255, 0, 0, 100))
        assertEquals("""{"28":"0007803e801f400000000"}""", TuyaProtocol.colourJumpDps(0, 255, 0, 50))
    }
}

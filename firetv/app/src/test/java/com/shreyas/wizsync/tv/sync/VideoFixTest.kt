package com.shreyas.wizsync.tv.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFixTest {
    private val s = 1_000_000_000L

    @Test fun `swapped exchanges red and blue only`() {
        val f = VideoSwapGate.swapped(Frame(2, 1, intArrayOf(0x0C1FFF, 0x808080)))
        assertEquals(0xFF1F0C, f.px[0])
        assertEquals(0x808080, f.px[1])
    }

    @Test fun `auto swaps only on a swapping device while audio plays and for a while after`() {
        var audio = false
        val g = VideoSwapGate { audio }
        assertFalse(g.shouldSwap(VideoFix.AUTO, true, 0))        // menus, nothing played yet
        audio = true
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 1 * s))      // playing
        assertFalse(g.shouldSwap(VideoFix.AUTO, false, 1 * s))    // device does not swap
        assertFalse(g.shouldSwap(VideoFix.AUTO, null, 1 * s))     // unknown device
        audio = false
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 5 * 60 * s)) // paused a few minutes
        assertFalse(g.shouldSwap(VideoFix.AUTO, true, 12 * 60 * s)) // long after: back in menus
    }

    @Test fun `on and off override`() {
        val g = VideoSwapGate { false }
        assertTrue(g.shouldSwap(VideoFix.ON, null, 0))
        assertFalse(g.shouldSwap(VideoFix.OFF, true, 0))
    }

    @Test fun `engine corrects a swapped red video frame`() {
        val src = object : FrameSource { override fun latest() = Frame(4, 4, IntArray(16) { 0x0C1FFF }) }
        val sent = mutableListOf<BulbCommand>()
        val sink = object : BulbSink {
            override fun send(ip: String, cmd: BulbCommand) { sent += cmd }
            override fun setState(ip: String, on: Boolean) {}
            override fun ping(ip: String) = true
        }
        val st = com.shreyas.wizsync.tv.store.Settings(com.shreyas.wizsync.tv.store.MapStore())
        st.upsertFromDiscovery(listOf(com.shreyas.wizsync.tv.wiz.Discovered("1.1.1.1", "mac0")))
        st.setPreset("instant")
        val e = SyncEngine(src, sink, st, clock = { 0L }, sleep = {}, videoGate = VideoSwapGate { true }, deviceSwaps = { true })
        e.tick(0)
        val c = sent.last()
        assertTrue("got $c", c.r > 200 && c.b < 60)
    }

    @Test fun `probe reads red as no swap and blue as swap`() {
        assertEquals(true, VideoProbe.decide(floatArrayOf(12f, 31f, 255f)))
        assertEquals(false, VideoProbe.decide(floatArrayOf(255f, 31f, 12f)))
        assertEquals(null, VideoProbe.decide(floatArrayOf(23f, 27f, 30f)))
    }

    @Test fun `after the sound stops a still picture keeps the fix and a new picture drops it`() {
        var audio = true
        val g = VideoSwapGate { audio }
        val film = Frame(8, 4, IntArray(32) { 0x0C1FFF })
        val menu = Frame(8, 4, IntArray(32) { 0x303A40 })
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 0, film))
        audio = false
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 2 * s, film))   // paused
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 60 * s, film))  // still paused
        assertFalse(g.shouldSwap(VideoFix.AUTO, true, 61 * s, menu)) // home screen
        assertFalse(g.shouldSwap(VideoFix.AUTO, true, 62 * s, film)) // stays off until sound again
        audio = true
        assertTrue(g.shouldSwap(VideoFix.AUTO, true, 70 * s, film))
    }
}

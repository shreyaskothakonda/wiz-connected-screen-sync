package com.shreyas.wizsync.tv.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacementGradientTest {
    private fun rgb(c: Int) = Triple((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)

    @Test fun `centre is white`() = assertEquals(0xFFFFFF, PlacementGradient.colorAt(0.5f, 0.5f))

    @Test fun `right edge is red and left edge is cyan`() {
        val (r, g, b) = rgb(PlacementGradient.colorAt(1f, 0.5f))
        assertTrue("got $r,$g,$b", r == 255 && g < 10 && b < 10)
        val (r2, g2, b2) = rgb(PlacementGradient.colorAt(0f, 0.5f))
        assertTrue("got $r2,$g2,$b2", r2 < 10 && g2 == 255 && b2 == 255)
    }

    @Test fun `corners all differ`() {
        val corners = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f).map { PlacementGradient.colorAt(it.first, it.second) }
        assertEquals(4, corners.toSet().size)
    }

    @Test fun `whole screen sends white`() {
        val c = PlacementGradient.commandFor(Zone.FULL)
        assertTrue(c.isWhite)
        assertEquals(100, c.dimming)
    }

    @Test fun `right middle box sends red at full brightness`() {
        val c = PlacementGradient.commandFor(Zone(0.75f, 0.25f, 1f, 0.75f))
        assertTrue("got $c", c.r == 255 && c.g < 20 && c.b < 20)
        assertEquals(100, c.dimming)
    }
}

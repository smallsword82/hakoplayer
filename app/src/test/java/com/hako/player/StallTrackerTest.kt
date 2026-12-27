package com.hako.player

import org.junit.Assert.assertEquals
import org.junit.Test

class StallTrackerTest {
    @Test fun tekDonmaTamponuDegistirmez() {
        assertEquals(0, StallTracker().onStall("a", 0, 1_000))
    }

    @Test fun sikDonmaBasamakBasamakBuyutur() {
        val t = StallTracker()
        t.onStall("a", 0, 1_000)
        assertEquals(3_000, t.onStall("a", 10_000, 1_000))
        assertEquals(3_000, t.onStall("a", 20_000, 1_000))
        assertEquals(6_000, t.onStall("a", 30_000, 1_000))
        t.onStall("a", 40_000, 1_000)
        assertEquals(12_000, t.onStall("a", 50_000, 1_000))
        t.onStall("a", 60_000, 1_000)
        assertEquals(12_000, t.onStall("a", 70_000, 1_000)) // en üst basamak
    }

    @Test fun seyrekDonmaSayilmaz() {
        val t = StallTracker()
        t.onStall("a", 0, 1_000)
        assertEquals(0, t.onStall("a", 60_001, 1_000))
    }

    @Test fun digerKanallarEtkilenmez() {
        val t = StallTracker()
        t.onStall("a", 0, 1_000); t.onStall("a", 1, 1_000)
        assertEquals(0, t.bufferMs("b"))
    }

    @Test fun ayarZatenYuksekseSonrakiBasamak() {
        val t = StallTracker()
        t.onStall("a", 0, 3_000)
        assertEquals(6_000, t.onStall("a", 1, 3_000))
    }

    @Test fun temizlenince_unutulur() {
        val t = StallTracker()
        t.onStall("a", 0, 1_000); t.onStall("a", 1, 1_000); t.clear()
        assertEquals(0, t.bufferMs("a"))
    }
}

package com.hako.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTest {
    @Test fun otomatikCihazaBakar() {
        assertTrue(Ui.isTv("auto", tvDevice = true))
        assertFalse(Ui.isTv("auto", tvDevice = false))
    }

    @Test fun secimCihazinOnuneGecer() {
        assertTrue(Ui.isTv("tv", tvDevice = false))
        assertFalse(Ui.isTv("touch", tvDevice = true))
    }

    @Test fun kaydirmaYonu() {
        assertEquals(Swipe.UP, Swipe.of(10f, -200f, 100f))
        assertEquals(Swipe.DOWN, Swipe.of(-20f, 200f, 100f))
        assertEquals(Swipe.RIGHT, Swipe.of(200f, 30f, 100f))
        assertEquals(Swipe.LEFT, Swipe.of(-200f, 30f, 100f))
    }

    @Test fun kisaVeCaprazHareketSayilmaz() {
        assertNull(Swipe.of(0f, 60f, 100f))
        assertNull(Swipe.of(200f, 190f, 100f))
    }
}

package com.hako.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRetryTest {
    private var now = 0L
    private val r = LiveRetry { now }
    private val empty = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED

    @Test fun bosYanittaUcDenemedenSonraVazgecmez() {
        assertEquals(300L, r.next(empty, null))
        assertEquals(1_500L, r.next(empty, null))
        assertFalse(r.slow)
        repeat(10) { now += 10_000; assertEquals(3_000L, r.next(empty, null)) }
        assertTrue(r.slow)
    }

    @Test fun ucDakikaSonraVazgecer() {
        repeat(4) { r.next(empty, null) }
        now = LiveRetry.LIMIT_MS + 1
        assertNull(r.next(empty, null))
        r.reset()
        assertNotNull(r.next(empty, null))
    }

    @Test fun kaliciHatadaUcDenemeyleKalir() {
        repeat(3) { assertNotNull(r.next(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404)) }
        assertNull(r.next(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404))
        r.reset()
        repeat(3) { r.next(PlaybackException.ERROR_CODE_DECODING_FAILED, null) }
        assertNull(r.next(PlaybackException.ERROR_CODE_DECODING_FAILED, null))
    }
}

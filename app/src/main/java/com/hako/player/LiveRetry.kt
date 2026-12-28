package com.hako.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource

/**
 * Canlı kanal açılamayınca ne zaman yeniden denenecek. Yoğun sunucular isteği bekletip boş yanıt verebiliyor
 * veya bir süre reddediyor; bu geçici olduğu için [LIMIT_MS] boyunca denemeye devam edilir.
 */
@OptIn(UnstableApi::class)
class LiveRetry(private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private var count = 0
    private var firstAt = 0L

    /** Kanal değişti veya görüntü geldi */
    fun reset() { count = 0 }

    /** Kullanıcıya bekletildiği söylensin mi (ilk iki deneme sessizdir) */
    val slow get() = count > 2

    /** Kaç ms sonra yeniden denenecek; null = vazgeç, hata göster */
    fun next(e: PlaybackException): Long? = next(e.errorCode, httpStatus(e))

    internal fun next(code: Int, http: Int?): Long? {
        val now = clock()
        if (count == 0) firstAt = now
        count++
        if (count > 3 && (!temporary(code, http) || now - firstAt > LIMIT_MS)) return null
        return when (count) { 1 -> 300L; 2 -> 1_500L; else -> 3_000L }
    }

    private fun httpStatus(e: Throwable): Int? = generateSequence(e) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

    companion object {
        const val LIMIT_MS = 180_000L
        /** Baştaki boş satırlar yazıyı ortadaki yükleniyor dairesinin altına indirir */
        const val WAITING = "\n\n\n\n\nSunucu yanıt vermiyor, yeniden deneniyor…"

        /** Bağlantı hatası, ret veya boş yanıt (biçim tanınmadı) geçicidir; 404 kalıcıdır */
        internal fun temporary(code: Int, http: Int?) = http != 404 && code in setOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
    }
}

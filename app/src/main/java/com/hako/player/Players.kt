package com.hako.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory

/** Tam ekran oynatıcı ve canlı TV önizlemesi için ortak ExoPlayer ayarları */
@OptIn(UnstableApi::class)
object Players {
    /**
     * Önizleme ⇄ tam ekran geçişinde devredilen canlı oynatıcı. Yayın kapatılıp yeniden açılmaz,
     * yalnızca görüntünün çizildiği pencere değişir. Alan taraf [take] ile alır; uymazsa bırakır.
     */
    private var handoff: ExoPlayer? = null

    fun give(p: ExoPlayer) { handoff?.takeIf { it !== p }?.release(); handoff = p }

    /** Devredilen oynatıcı bu adresi oynuyorsa onu verir; değilse serbest bırakır ve null döner */
    fun take(url: String?): ExoPlayer? {
        val p = handoff ?: return null
        handoff = null
        if (url != null && p.currentMediaItem?.localConfiguration?.uri?.toString().let { it == url || it == liveUrl(url) }) return p
        p.release()
        return null
    }

    fun build(ctx0: Context, live: Boolean): ExoPlayer {
        // Oynatıcı ekranlar arasında devredilebildiği için aktivite değil uygulama bağlamı kullanılır
        val ctx = ctx0.applicationContext
        val dsf = OkHttpDataSource.Factory(Net.client).setUserAgent(Net.UA)
        val extractors = DefaultExtractorsFactory()
            // Anahtar kareyi beklemeden başlat + erişim birimlerini erken algıla (daha hızlı ilk görüntü)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
                or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
            .setConstantBitrateSeekingEnabled(true)
        val renderers = DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
            // Önce cihazın kendi çözücüleri; çözemediği ses biçiminde (ör. MP2) FFmpeg devreye girer
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        // Açılış: canlıda ayardaki süre (varsayılan 0.5 sn), film/dizide 1 sn veri gelince oynat (Media3 varsayılanı 2.5 sn)
        val startMs = if (live) Settings.liveStartMs else 1_000
        // Takılmadan sonra yeniden başlamak için: başlangıcın iki katı, 1-3 sn arası
        val rebufferMs = if (live) (startMs * 2).coerceIn(1_000, 3_000) else 2_000
        val maxMs = Settings.bufferSec * 1_000
        val loadControl = AdaptiveLoadControl(minOf(15_000, maxMs), maxMs, startMs, rebufferMs)
        return ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(loadControl)
            // Ses odağı istenir: araçtaki radyo/diğer müzik uygulaması durur, çıkınca geri döner
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsf, extractors)
                .also { if (live) it.setLoadErrorHandlingPolicy(LiveRetryPolicy()) })
            .build()
            .also { if (live) it.addListener(StallListener(it, loadControl, rebufferMs)) }
    }

    /** Oynatma sırasında en az tamponu değiştirilebilen yükleme denetimi (yeniden bağlanma gerekmez) */
    private class AdaptiveLoadControl(minMs: Int, maxMs: Int, startMs: Int, rebufferMs: Int) : DefaultLoadControl(
        DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE), minMs, maxMs, startMs, rebufferMs,
        DEFAULT_TARGET_BUFFER_BYTES, true, DEFAULT_BACK_BUFFER_DURATION_MS, DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME
    ) {
        /** Ana iş parçacığında yazılır, oynatma iş parçacığında okunur */
        @Volatile var floorMs = 0

        override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
            if (!super.shouldStartPlayback(parameters)) return false
            // Büyük tampon yalnızca donmadan sonra beklenir; kanal açılışı en fazla 3 sn uzar
            var needUs = (if (parameters.rebuffering) floorMs else minOf(floorMs, 3_000)) * 1_000L
            // HLS canlı penceresinden uzun beklenmez (DefaultLoadControl ile aynı kural)
            if (parameters.targetLiveOffsetUs != C.TIME_UNSET) needUs = minOf(needUs, parameters.targetLiveOffsetUs / 2)
            return parameters.bufferedDurationUs / parameters.playbackSpeed >= needUs
        }
    }

    /** Sunucu isteği reddetti (403): tek bağlantılı hesapta çoğunlukla önceki kanal hâlâ açık sayılıyor */
    private fun refused(t: Throwable?) =
        generateSequence(t) { it.cause }.any { it is HttpDataSource.InvalidResponseCodeException && it.responseCode == 403 }

    /** Kanal bir dakika boyunca reddedildi: yeniden denemek anlamsız, hata gösterilir */
    fun refusedForGood(e: PlaybackException) = refused(e)

    /**
     * Bazı sunucular kapatılan kanalı 10-45 sn daha açık sayıp yenisini reddeder. Hata göstermek yerine
     * saniyede bir denenir; sunucu izin verir vermez kanal açılır. Diğer hatalarda Media3'ün davranışı geçerli.
     */
    private class LiveRetryPolicy : DefaultLoadErrorHandlingPolicy() {
        private var firstAt = 0L

        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (!refused(info.exception)) return if (info.errorCount > 3) C.TIME_UNSET else super.getRetryDelayMsFor(info)
            val now = android.os.SystemClock.elapsedRealtime()
            if (info.errorCount == 1) firstAt = now
            return if (now - firstAt > 60_000) C.TIME_UNSET else if (info.errorCount == 1) 300 else 1_000
        }

        // Ne zaman vazgeçileceğine getRetryDelayMsFor karar verir
        override fun getMinimumLoadableRetryCount(dataType: Int) = Int.MAX_VALUE
    }

    private val stalls = StallTracker()

    /** Oynarken tamponu boşalan (donan) kanalları sayar ve tamponu kanala göre ayarlar */
    private class StallListener(val p: ExoPlayer, val lc: AdaptiveLoadControl, val baseMs: Int) : Player.Listener {
        private var wasReady = false
        private fun key() = p.currentMediaItem?.localConfiguration?.uri?.toString()

        // Kanal değişimi, yeniden bağlanma ve sarma donma sayılmaz
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            wasReady = false
            lc.floorMs = stalls.bufferMs(key())
        }
        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) wasReady = false
        }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING && wasReady && p.playWhenReady) key()?.let {
                lc.floorMs = stalls.onStall(it, android.os.SystemClock.elapsedRealtime(), baseMs)
            }
            wasReady = state == Player.STATE_READY
        }
    }


    /**
     * "Otomatik" yayın formatında sunucu bir kanalın MPEG-TS bağlantısını kestiyse o kanal bu oturum boyunca HLS ile açılır.
     * HLS'te yayın parça parça istendiği için kesinti görüntüye yansımaz; MPEG-TS ise kanalları daha hızlı açar.
     * Uygulama her açılışta (ve liste değişince) yine MPEG-TS ile başlar.
     */
    /** Yalnızca kesinti yaşanan kanallar HLS'e geçer; diğerleri MPEG-TS ile hızlı açılmaya devam eder */
    private val hlsChannels: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Yeni liste / yeni oturum: tüm kanallar yine MPEG-TS ile başlar */
    fun resetFallback() { hlsChannels.clear(); stalls.clear() }

    private fun canFallback(url: String) = Settings.liveFormat == "auto" && Session.playlist?.type == "xtream" &&
        url.contains("/live/") && url.endsWith(".ts")

    /** Oynatılacak gerçek adres: kanal HLS'e geçtiyse Xtream canlı adresinin uzantısı .m3u8 olur */
    fun liveUrl(url: String): String = if (url in hlsChannels && canFallback(url)) url.dropLast(3) + ".m3u8" else url

    /** Canlı yayın bitti (sunucu kesti): bu kanal ilk kez kesildiyse HLS'e geç, değilse aynı adrese yeniden bağlan */
    fun onLiveEnded(p: ExoPlayer, url: String?): Boolean {
        if (url != null && url !in hlsChannels && canFallback(url)) {
            hlsChannels += url
            p.setMediaItem(mediaItem(url))
            p.prepare()
            p.playWhenReady = true
            return true
        }
        return reconnectLive(p)
    }

    /**
     * Canlı yayın "bitti" (sunucu bağlantıyı kapattı): aynı adrese yeniden bağlanır.
     * Bazı sunucular birkaç saniyelik veri gönderip bağlantıyı keser; eskiden görüntü burada donup kalıyordu.
     * Yayın gerçekten kapalıysa sonsuz döngüye girmesin: 30 sn içinde 5 denemeden sonra false döner.
     */
    fun reconnectLive(p: ExoPlayer): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        reconnects.removeAll { now - it > 30_000 }
        if (reconnects.size >= 5) return false
        reconnects += now
        val item = p.currentMediaItem ?: return false
        p.setMediaItem(item)
        p.prepare()
        p.playWhenReady = true
        return true
    }
    private val reconnects = ArrayList<Long>()

    /** Devralınan oynatıcı hata/boşta durumundaysa yeniden hazırla */
    fun revive(p: ExoPlayer) {
        if (p.playerError != null || p.playbackState == androidx.media3.common.Player.STATE_IDLE) p.prepare()
        p.playWhenReady = true
    }

    fun mediaItem(url0: String): MediaItem {
        val url = liveUrl(url0)
        return MediaItem.Builder().setUri(url).apply {
            if (url.contains(".m3u8", true)) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
    }
}

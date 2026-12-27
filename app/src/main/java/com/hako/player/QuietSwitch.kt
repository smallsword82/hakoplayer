package com.hako.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

/**
 * Kanal değişirken ekran kararmaz ve yükleniyor dairesi hemen çıkmaz: yeni görüntü gelene kadar eski kare kalır.
 * [delayMs] içinde görüntü gelmezse (sunucu bekletiyorsa) eski kare kalkar ve daire gösterilir.
 */
@OptIn(UnstableApi::class)
class QuietSwitch(private val view: PlayerView, private val delayMs: Long) : Player.Listener {
    private val showSpinner = Runnable {
        dropFrame()
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
    }

    fun attach(p: Player) {
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        p.addListener(this)
        onPlaybackStateChanged(p.playbackState)
    }

    fun detach(p: Player) {
        p.removeListener(this)
        view.removeCallbacks(showSpinner)
        dropFrame()
    }

    /** Eski görüntü ekranda kalmasın (ör. yetişkin kanaldan çıkarken) */
    fun dropFrame() = view.setKeepContentOnPlayerReset(false)

    override fun onPlaybackStateChanged(state: Int) {
        view.removeCallbacks(showSpinner)
        when (state) {
            Player.STATE_BUFFERING -> view.postDelayed(showSpinner, delayMs)
            Player.STATE_READY -> {
                view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                view.setKeepContentOnPlayerReset(true)
            }
        }
    }

    override fun onPlayerError(error: PlaybackException) = dropFrame()
}

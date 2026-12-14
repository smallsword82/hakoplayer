package com.hako.player

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import coil.load
import kotlinx.coroutines.launch

/**
 * Film detay paneli: afiş, özet, yıl/süre/tür/puan, yönetmen ve oyuncular.
 * Bilgiler IPTV sağlayıcısının get_vod_info yanıtından gelir (ek anahtar gerekmez).
 * Oynatma sırası (önceki/sonraki film) Session.queue ile açılmadan önce hazırlanır.
 */
class MovieActivity : AppCompatActivity() {
    private lateinit var store: Store
    private lateinit var item: Item

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val q = Session.queue
        val it0 = q.getOrNull(Session.queueIndex); val src = Session.source; val pl = Session.playlist
        if (it0 == null || src == null || pl == null) { finish(); return }
        item = it0
        store = Store(this)
        setContentView(R.layout.activity_movie)

        findViewById<TextView>(R.id.title).text = item.name
        findViewById<ImageView>(R.id.poster).load(item.logo) { crossfade(false) }
        findViewById<TextView>(R.id.meta).text = item.extra?.let { "★ $it" } ?: ""

        val play = findViewById<TextView>(R.id.btnPlay)
        play.setOnClickListener { play(fromStart = false) }
        findViewById<TextView>(R.id.btnRestart).setOnClickListener { play(fromStart = true) }
        val fav = findViewById<TextView>(R.id.btnFav)
        fun favText() { fav.text = if (store.isFav(pl.id, item)) "★  Favoride" else "☆  Favori" }
        favText()
        fav.setOnClickListener { store.toggleFav(pl.id, item); favText() }
        play.requestFocus()

        val progress = findViewById<View>(R.id.progress)
        lifecycleScope.launch {
            val info = try { src.movieInfo(item) } catch (_: Exception) { null }
            progress.visibility = View.GONE
            if (isFinishing || isDestroyed) return@launch
            show(info)
        }
    }

    override fun onResume() {
        super.onResume()
        updateResume() // oynatıcıdan dönünce "Devam et" konumu güncellenir
    }

    private fun show(info: MovieInfo?) {
        val plot = findViewById<TextView>(R.id.plot)
        if (info == null) { plot.text = "Bu film için sağlayıcı açıklama göndermedi."; return }
        info.poster?.takeIf { it != item.logo }?.let { findViewById<ImageView>(R.id.poster).load(it) { crossfade(true) } }
        info.backdrop?.let { findViewById<ImageView>(R.id.backdrop).load(it) { crossfade(true) } }
        if (info.originalName.isNotBlank()) findViewById<TextView>(R.id.origName).apply { text = info.originalName; visibility = View.VISIBLE }
        val rating = info.rating.ifBlank { item.extra.orEmpty() }
        findViewById<TextView>(R.id.meta).text = listOf(info.year, info.duration, info.genre, info.country,
            if (rating.isNotBlank()) "★ $rating" else "").filter { it.isNotBlank() }.joinToString("  •  ")
        plot.text = info.plot.ifBlank { "Bu film için açıklama yok." }
        if (info.director.isNotBlank()) findViewById<TextView>(R.id.director).apply { text = "Yönetmen: ${info.director}"; visibility = View.VISIBLE }
        if (info.cast.isNotBlank()) findViewById<TextView>(R.id.cast).apply { text = "Oyuncular: ${info.cast}"; visibility = View.VISIBLE }
    }

    private fun updateResume() {
        val url = item.url ?: return
        val pos = store.position(url)
        val play = findViewById<TextView>(R.id.btnPlay)
        val restart = findViewById<TextView>(R.id.btnRestart)
        if (pos > 30_000) { // oynatıcı da 30 sn'den sonrasını kaldığı yerden açar
            play.text = "▶  Devam et (${fmt(pos)})"
            restart.visibility = View.VISIBLE
        } else {
            play.text = "▶  Oynat"
            restart.visibility = View.GONE
        }
    }

    private fun play(fromStart: Boolean) {
        val url = item.url ?: return
        if (fromStart) store.setPosition(url, 0)
        // Bu ekranda iken sıra başka bir yerde değişmiş olabilir: bu filme geri kur
        val q = Session.queue
        val idx = q.indexOfFirst { it.key == item.key }
        if (idx >= 0) Session.queueIndex = idx else { Session.queue = listOf(item); Session.queueIndex = 0 }
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s % 60) else "%d:%02d".format(m, s % 60)
    }
}

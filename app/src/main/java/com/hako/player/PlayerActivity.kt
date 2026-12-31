package com.hako.player

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.activity.OnBackPressedCallback
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import coil.load
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private lateinit var quiet: QuietSwitch
    private var playing: Item? = null
    private lateinit var overlay: View
    private lateinit var tvError: TextView
    private lateinit var store: Store
    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable { overlay.visibility = View.GONE }
    private var overlayUntil = 0L
    private var epgJob: Job? = null
    private var retries = 0
    private val liveRetry = LiveRetry()
    private var lastZapAt = 0L
    private val startPending = Runnable { play() }
    private val retryRunnable = Runnable { player?.let { it.prepare(); it.playWhenReady = true } }
    private var digits = ""
    private val digitJump = Runnable { jumpToNumber() }

    // Tam ekran şeffaf liste: OK / Sol ile kanallar, ikinci Sol ile kategoriler
    private lateinit var channelPanel: View
    private lateinit var rvChannels: RecyclerView
    private lateinit var panelAdapter: ItemAdapter
    private lateinit var panelCats: View
    private lateinit var rvPanelCats: RecyclerView
    private val panelCatAdapter = CategoryAdapter(
        isLocked = { c -> Session.playlist?.let { Parental.isLocked(it.id, Kind.LIVE, c.id, c.name) } == true },
    ) { openPanelCategory(it) }
    /** Sunucudan gelen canlı TV kategorileri (bir kez yüklenir; gizleme/kilit her açılışta yeniden uygulanır) */
    private var rawLiveCats: List<Category>? = null
    private val hidePanel = Runnable { hideChannelPanel() }
    private val panelBack = object : OnBackPressedCallback(false) {
        // Geri: önce kategoriler, sonra kanal listesi kapanır
        override fun handleOnBackPressed() = if (catsVisible) hidePanelCategories() else hideChannelPanel()
    }
    private val panelVisible get() = ::channelPanel.isInitialized && channelPanel.visibility == View.VISIBLE
    private val catsVisible get() = ::panelCats.isInitialized && panelCats.visibility == View.VISIBLE

    private val current get() = Session.queue.getOrNull(Session.queueIndex)
    private val isLive get() = current?.kind == Kind.LIVE

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Session.queue.isEmpty()) { finish(); return }
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()
        store = Store(this)
        view = findViewById(R.id.playerView)
        overlay = findViewById(R.id.overlay)
        tvError = findViewById(R.id.tvError)

        findViewById<View>(R.id.btnPrev).setOnClickListener { zap(-1) }
        findViewById<View>(R.id.btnNext).setOnClickListener { zap(+1) }
        findViewById<View>(R.id.btnAspect).setOnClickListener { cycleResize() }
        findViewById<View>(R.id.btnList).setOnClickListener { showChannelPanel() }
        findViewById<View>(R.id.btnPanelCats).setOnClickListener { if (catsVisible) hidePanelCategories() else showPanelCategories() }
        for (id in intArrayOf(R.id.btnPrev, R.id.btnNext, R.id.btnAspect, R.id.btnList)) findViewById<TextView>(id).let {
            Ui.roomy(it, 56)
            if (Ui.touch) { it.minWidth = (56 * resources.displayMetrics.density).toInt(); it.gravity = android.view.Gravity.CENTER }
        }
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            if (v == View.VISIBLE) showOverlay(autoHide = false)
            else if (!isLive) overlay.visibility = View.GONE
            else {
                // Canlı yayında Sağ ile açılan panel kapanınca tekrar devre dışı: yön tuşları kanal değiştirsin
                handler.post { if (!panelVisible) view.useController = false }
                handler.removeCallbacks(hideOverlay)
                // Panel açıkken kanal değiştiyse yeni kanalın adı kendi süresince kalsın
                handler.postDelayed(hideOverlay, maxOf(1500L, overlayUntil - android.os.SystemClock.uptimeMillis()))
            }
        })

        setupChannelPanel()
        // Alt bar: ⚙ yerine Görüntü oranı / Ses / Altyazı / Hız düğmeleri
        setupBottomBar()
        view.post { applyAspect() } // kayıtlı görüntü oranı

        // Önizlemedeki canlı yayın devredildiyse yeniden bağlanmadan devam et
        val adopted = if (isLive) Players.take(current?.url) else Players.take(null)
        player = (adopted ?: Players.build(this, isLive)).also { p ->
            view.player = p
            p.addListener(playerListener)
            quiet = QuietSwitch(view, if (isLive) 1500 else 400).also { it.attach(p) }
        }
        if (adopted != null) { Players.revive(adopted); play(reload = false) } else play()
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) = handleError(error)
        override fun onTracksChanged(tracks: Tracks) { refreshBottomBar(); checkAudio(tracks) }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) { retries = 0; liveRetry.reset(); tvError.visibility = View.GONE }
            // Bölüm bitti: iptal edilmediyse sonraki bölüm. Film bitince başka filme geçilmez.
            if (state == Player.STATE_ENDED && nextEpisode != null && !nextCancelled) playNextEpisode()
            // Sunucu bağlantıyı kesti: canlı yayına yeniden bağlan (görüntü donmasın)
            if (state == Player.STATE_ENDED && isLive) player?.let {
                if (!Players.onLiveEnded(it, current?.url)) {
                    tvError.text = "Yayın kesildi\n${current?.name ?: ""}\n\n$zapHint"
                    tvError.visibility = View.VISIBLE
                }
            }
        }
    }

    /** reload = false: oynatıcı zaten bu yayını oynuyor (önizlemeden devralındı), yalnızca ekran hazırlanır */
    private fun play(reload: Boolean = true) {
        val item = current ?: return
        val url = item.url ?: return
        val p = player ?: return
        handler.removeCallbacks(startPending)
        handler.removeCallbacks(retryRunnable)
        liveRetry.reset()
        tvError.visibility = View.GONE
        if (playing?.let { Parental.isAdultItem(it) } == true) quiet.dropFrame()
        playing = item
        if (reload) {
            saveProgress()
            // Eski yayın setMediaItem ile hemen bırakılır (bağlantı kapanır); stop() çağrılmaz:
            // çözücüler kapatılıp yeniden açılmadığı için kanal daha hızlı açılır
            p.setMediaItem(Players.mediaItem(url))
            if (!isLive) {
                val pos = store.position(url)
                if (pos > 30_000) {
                    p.seekTo(pos)
                    Toast.makeText(this, "Kaldığınız yerden devam ediliyor", Toast.LENGTH_SHORT).show()
                }
            }
            p.prepare()
            p.playWhenReady = true
        }
        // Canlı yayında play/pause paneli yalnızca Sağ ile açılır: kanal değiştirirken ortaya çıkıp yön tuşlarını kapmasın
        view.useController = !isLive
        // Canlı yayında önceki/sonraki ve 10 sn atlama düğmeleri anlamsız; oynat/duraklat ve ayarlar kalır
        // Ortadaki ⏮ ⏭ hiç gösterilmez (bölüm geçişi alt bardaki "Sonraki bölüm" ile)
        view.setShowPreviousButton(false); view.setShowNextButton(false)
        view.setShowRewindButton(!isLive); view.setShowFastForwardButton(!isLive)
        hideNextCard(); nextCancelled = false
        handler.removeCallbacks(nextTick)
        if (nextEpisode != null) handler.postDelayed(nextTick, 1000)
        Session.playlist?.let { pl -> if (item.kind != Kind.EPISODE) store.addRecent(pl.id, item) }
        showOverlay(autoHide = true)
        loadEpg(item)
    }

    private fun handleError(e: PlaybackException) {
        val p = player ?: return
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            p.seekToDefaultPosition(); p.prepare(); return
        }
        if (isLive) liveRetry.next(e)?.let { wait ->
            if (liveRetry.slow) { tvError.text = "${LiveRetry.WAITING}\n${current?.name ?: ""}"; tvError.visibility = View.VISIBLE }
            handler.removeCallbacks(retryRunnable)
            handler.postDelayed(retryRunnable, wait)
            return
        }
        if (!isLive && retries < 3) {
            retries++
            // İlk tekrar hemen, sonrakiler artan bekleme ile
            handler.postDelayed(retryRunnable, if (retries == 1) 300L else 1000L * retries)
            return
        }
        tvError.text = "Oynatılamadı (${e.errorCodeName})\n${current?.name ?: ""}\n\n$zapHint"
        tvError.visibility = View.VISIBLE
    }

    private fun zap(dir: Int, wrap: Boolean = true) {
        val n = Session.queue.size
        if (n <= 1) return
        var i = Session.queueIndex + dir
        if (i !in 0 until n) { if (!wrap) return; i = (i + n) % n }
        Session.queueIndex = i
        retries = 0
        startWithDebounce()
    }

    /**
     * Tek basışta kanal anında açılır. Tuşa arka arkaya basılırsa (kanal tarama) sadece
     * kanal adı güncellenir; yayın, durulan kanalda açılır. Böylece her ara kanal için
     * sunucuya boşuna bağlantı açılmaz.
     */
    private fun startWithDebounce() {
        val now = android.os.SystemClock.uptimeMillis()
        val rapid = now - lastZapAt < 350
        lastZapAt = now
        handler.removeCallbacks(startPending)
        if (rapid) {
            showOverlay(autoHide = true)
            handler.postDelayed(startPending, 250)
        } else play()
    }

    private fun onDigit(d: Int) {
        if (!isLive || digits.length >= 5) return
        digits += d
        overlay.visibility = View.VISIBLE
        findViewById<TextView>(R.id.ovTitle).text = "Kanal: ${digits}_"
        findViewById<TextView>(R.id.ovEpg).text = ""
        handler.removeCallbacks(hideOverlay)
        handler.removeCallbacks(digitJump)
        handler.postDelayed(digitJump, 1200)
    }

    private fun jumpToNumber() {
        val n = digits.toIntOrNull(); digits = ""
        if (n == null || n < 1 || n > Session.queue.size) {
            Toast.makeText(this, "Kanal bulunamadı", Toast.LENGTH_SHORT).show(); showOverlay(true); return
        }
        Session.queueIndex = n - 1
        retries = 0
        play()
    }

    private fun showOverlay(autoHide: Boolean) {
        val item = current ?: return
        // Kanal listesi açıkken üst bilgi çubuğu listenin üstüne binmesin
        if (panelVisible) return
        val idx = Session.queueIndex + 1
        findViewById<TextView>(R.id.ovTitle).text = if (isLive) "$idx  ${item.name}" else item.name
        findViewById<ImageView>(R.id.ovLogo).load(item.logo)
        // Üst bardaki ◀ ▶ yalnızca canlı TV'de (kanal değiştirme); film/dizide sadece ad görünür
        val showZap = isLive && Session.queue.size > 1
        findViewById<View>(R.id.btnAspect).visibility = if (isLive) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnList).visibility = if (showZap && (Ui.touch || touched)) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnBack).visibility = if (Ui.touch || touched) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnPrev).visibility = if (showZap) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnNext).visibility = if (showZap) View.VISIBLE else View.GONE
        // Bilgi çubuğu her açıldığında program bilgisi güncel saate göre yeniden alınır
        if (overlay.visibility != View.VISIBLE && item.kind == Kind.LIVE) loadEpg(item)
        overlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideOverlay)
        overlayUntil = if (autoHide) android.os.SystemClock.uptimeMillis() + 5000 else 0L
        if (autoHide) handler.postDelayed(hideOverlay, 5000)
    }

    private fun loadEpg(item: Item) {
        val ep = findViewById<TextView>(R.id.ovEpg)
        ep.text = ""
        epgJob?.cancel()
        if (item.kind != Kind.LIVE) return
        epgJob = lifecycleScope.launch {
            val list = ExtEpg.shortEpg(item)
            val f = Settings.timeFormat()
            ep.text = list.take(2).mapIndexed { i, e ->
                "${if (i == 0) "Şimdi" else "Sonra"}  ${f.format(Date(e.start))}-${f.format(Date(e.end))}  ${e.title}"
            }.joinToString("\n")
        }
    }

    // ---------- Kanal listesi (CH+/CH-) ----------

    private fun setupChannelPanel() {
        channelPanel = findViewById(R.id.channelPanel)
        rvChannels = findViewById(R.id.rvChannels)
        val favKeys = Session.playlist?.let { pl -> store.favorites(pl.id).map { it.key }.toHashSet() } ?: hashSetOf()
        panelAdapter = ItemAdapter(false, { it.key in favKeys }, { _, pos -> pickChannel(pos) }, { _, _ -> })
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = panelAdapter
        (rvChannels.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        panelCats = findViewById(R.id.panelCats)
        rvPanelCats = findViewById(R.id.rvPanelCats)
        rvPanelCats.layoutManager = LinearLayoutManager(this)
        rvPanelCats.adapter = panelCatAdapter
        (rvPanelCats.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        onBackPressedDispatcher.addCallback(this, panelBack)
    }

    /** CH/PRG ±: kanalı doğrudan değiştirir; liste zaten açıksa imleci yeni kanala taşır */
    private fun channelKey(dir: Int) {
        zap(dir)
        if (panelVisible) showChannelPanel()
    }

    /** Listeyi açar ya da açıksa oynayan kanalı vurgulayıp imleci ona taşır */
    private fun showChannelPanel() {
        if (!isLive || Session.queue.size <= 1) return
        // Kategorilerden başka bir liste gezilirken kanal değiştiyse oynayan listeye dön
        if (panelAdapter.items !== Session.queue) {
            panelAdapter.items = Session.queue
            findViewById<TextView>(R.id.tvPanelTitle).text = queueTitle()
        }
        if (!panelVisible) {
            findViewById<TextView>(R.id.tvPanelTitle).text = queueTitle()
            overlay.visibility = View.GONE
            handler.removeCallbacks(hideOverlay)
            view.hideController()
            view.useController = false
            findViewById<View>(R.id.btnPanelCats).visibility = if (Ui.touch || touched) View.VISIBLE else View.GONE
            channelPanel.visibility = View.VISIBLE
            panelBack.isEnabled = true
        }
        panelAdapter.activeKey = current?.key
        focusPanelRow(Session.queueIndex)
        bumpPanelTimer()
    }

    /** Liste başlığı: tek kategoriden geliyorsa kategori adı */
    private fun queueTitle(list: List<Item> = Session.queue): String {
        val cat = list.firstOrNull()?.categoryId
        val name = if (cat != null && list.all { it.categoryId == cat })
            Session.catNames[Parental.catKey(Kind.LIVE, cat)] else null
        return "${name ?: "Kanallar"} (${list.size})"
    }

    private fun focusPanelRow(pos: Int) = focusRow(rvChannels, pos)

    private fun focusRow(rv: RecyclerView, pos: Int) {
        val lm = rv.layoutManager as LinearLayoutManager
        val v = lm.findViewByPosition(pos)
        if (v != null) { v.requestFocus(); return }
        // Görünmüyorsa ortaya kaydırıp çizilince odakla
        lm.scrollToPositionWithOffset(pos, rv.height / 3)
        rv.post { lm.findViewByPosition(pos)?.requestFocus() }
    }

    /** İkinci Sol: kanal listesinin solunda kategoriler açılır, imleç izlenen kategoride */
    private fun showPanelCategories() {
        val src = Session.source ?: return
        lifecycleScope.launch {
            val raw = rawLiveCats ?: try { src.categories(Kind.LIVE) } catch (_: Exception) { return@launch }
            rawLiveCats = raw
            // "Tümü" yok (yetişkin kanal karışmasın); "Tamamen gizle" modundaki yetişkin kategoriler görünmez
            val plId = Session.playlist?.id ?: return@launch
            val hidden = Settings.hiddenCats(plId)
            val cats = raw.filter { it.id != "*" && it.count > 0 && !Parental.isCatHidden(plId, Kind.LIVE, it.id, it.name, hidden) }
            if (cats.isEmpty() || !panelVisible) return@launch
            panelCatAdapter.items = cats
            val curCat = panelAdapter.items.firstOrNull()?.categoryId ?: current?.categoryId
            panelCatAdapter.selectedId = curCat
            panelCats.visibility = View.VISIBLE
            focusRow(rvPanelCats, cats.indexOfFirst { it.id == curCat }.coerceAtLeast(0))
            bumpPanelTimer()
        }
    }

    private fun hidePanelCategories() {
        panelCats.visibility = View.GONE
        focusChannelsFromCats()
    }

    /** İmleci kanal listesine taşır (oynayan kanal listedeyse onun üstüne) */
    private fun focusChannelsFromCats() {
        val idx = panelAdapter.items.indexOfFirst { it.key == current?.key }
        focusPanelRow(if (idx >= 0) idx else 0)
    }

    /** Kategori seçilince o kategorinin kanalları listeye gelir (kilitliyse PIN sorulur) */
    private fun openPanelCategory(c: Category) {
        val src = Session.source ?: return
        val pl = Session.playlist ?: return
        if (Parental.isLocked(pl.id, Kind.LIVE, c.id, c.name)) {
            handler.removeCallbacks(hidePanel) // PIN girilirken liste kapanmasın
            Parental.askPin(this, "${c.name} kilitli") { panelCatAdapter.notifyItemRangeChanged(0, panelCatAdapter.itemCount); openPanelCategory(c) }
            return
        }
        lifecycleScope.launch {
            val all = try { src.items(Kind.LIVE) } catch (_: Exception) { return@launch }
            val list = withContext(Dispatchers.Default) {
                all.filter { it.categoryId == c.id && it.url != null && !Parental.isItemLocked(pl.id, it) }
            }
            if (list.isEmpty()) {
                Toast.makeText(this@PlayerActivity, "Bu kategoride kanal yok", Toast.LENGTH_SHORT).show(); return@launch
            }
            panelAdapter.items = list
            panelAdapter.activeKey = current?.key
            findViewById<TextView>(R.id.tvPanelTitle).text = "${c.name} (${list.size})"
            panelCatAdapter.selectedId = c.id
            panelCats.visibility = View.GONE
            focusChannelsFromCats()
            bumpPanelTimer()
        }
    }

    private fun bumpPanelTimer() {
        handler.removeCallbacks(hidePanel)
        handler.postDelayed(hidePanel, 8000)
    }

    private fun hideChannelPanel() {
        handler.removeCallbacks(hidePanel)
        if (!::channelPanel.isInitialized) return
        channelPanel.visibility = View.GONE
        panelCats.visibility = View.GONE
        panelBack.isEnabled = false
        view.useController = !isLive
        view.requestFocus()
    }

    private fun pickChannel(pos: Int) {
        hideChannelPanel()
        // Başka kategoriden seçildiyse kanal değiştirme sırası o kategori olur
        val list = panelAdapter.items
        if (list !== Session.queue) {
            if (pos !in list.indices) return
            Session.queue = list
            Session.queueIndex = pos
            retries = 0
            play()
            return
        }
        if (pos !in Session.queue.indices) return
        if (pos != Session.queueIndex) {
            Session.queueIndex = pos
            retries = 0
            play()
        } else showOverlay(autoHide = true)
    }

    /** Görüntü oranı seçenekleri: (ayar değeri, ekranda görünen ad) */
    private val aspects = listOf(
        "fit" to "Otomatik (yayının kendi oranı)", "16:9" to "16:9", "16:10" to "16:10", "4:3" to "4:3",
        "21:9" to "21:9 (sinema)", "5:4" to "5:4", "fill" to "Ekranı doldur (uzat)", "zoom" to "Yakınlaştır (kırp)",
    )

    /** Görüntü oranı listesi; seçim kaydedilir ve tüm yayınlarda geçerli olur */
    private fun cycleResize(anchor: View? = barAspect) {
        val cur = aspects.indexOfFirst { it.first == Settings.aspect }.coerceAtLeast(0)
        popupMenu(anchor, "Görüntü oranı", aspects.map { (k, name) ->
            name to { Settings.aspect = k; applyAspect() }
        }, checked = cur)
    }

    private var menuPopup: android.widget.PopupWindow? = null

    /**
     * Basılan alt bar düğmesinin hemen üstünde, yukarı doğru açılan yarı saydam menü.
     * checked: seçili satır (✓ ile işaretlenir ve odak oraya gelir).
     */
    private fun popupMenu(anchor: View?, title: String, rows: List<Pair<String, () -> Unit>>, checked: Int = -1) {
        menuPopup?.dismiss()
        val dp = resources.displayMetrics.density
        val box = object : android.widget.LinearLayout(this) {
            // Açılır menü ayrı penceredir: geçiş sesleri burada da çalsın
            override fun dispatchKeyEvent(e: KeyEvent): Boolean { NavSounds.key(context, e); return super.dispatchKeyEvent(e) }
        }.apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_popup)
            setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
        }
        box.addView(TextView(this).apply {
            text = title; textSize = 13f; setTextColor(0xFF8B95B5.toInt())
            setPadding((14 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt(), (6 * dp).toInt())
        })
        val pw = android.widget.PopupWindow(box, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        var focusRow: View? = null
        rows.forEachIndexed { i, (label, action) ->
            val tv = TextView(this).apply {
                text = (if (checked >= 0) (if (i == checked) "✓  " else "     ") else "") + label
                textSize = 17f; setTextColor(0xFFE8ECF8.toInt())
                minWidth = (240 * dp).toInt()
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (10 * dp).toInt())
                setBackgroundResource(R.drawable.bg_item)
                isFocusable = true; isClickable = true
                setOnClickListener { pw.dismiss(); action(); refreshBottomBar() }
            }
            box.addView(tv)
            if (i == checked.coerceAtLeast(0)) focusRow = tv
        }
        // Menü açıkken oynatıcı paneli kendiliğinden kapanmasın
        view.controllerShowTimeoutMs = 0
        pw.setOnDismissListener {
            if (menuPopup === pw) menuPopup = null
            view.controllerShowTimeoutMs = 8000
            if (view.isControllerFullyVisible) { view.showController(); anchor?.requestFocus() }
        }
        menuPopup = pw
        box.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2)
        if (anchor != null && anchor.isShown) {
            anchor.getLocationOnScreen(loc)
            // Düğmeyle ortalı (ekrandan taşmadan), düğmenin hemen üstünde
            val x = (loc[0] + anchor.width / 2 - box.measuredWidth / 2)
                .coerceIn((8 * dp).toInt(), (view.width - box.measuredWidth - (8 * dp).toInt()).coerceAtLeast(0))
            val y = (loc[1] - box.measuredHeight - (8 * dp).toInt()).coerceAtLeast((8 * dp).toInt())
            pw.showAtLocation(view, android.view.Gravity.NO_GRAVITY, x, y)
        } else pw.showAtLocation(view, android.view.Gravity.BOTTOM or android.view.Gravity.END, (24 * dp).toInt(), (90 * dp).toInt())
        focusRow?.post { focusRow?.requestFocus() }
    }

    /** Ses gelmiyorsa nedenini söyle: yayında ses yok mu, yoksa ses biçimi cihazda çözülemiyor mu */
    private fun checkAudio(tracks: Tracks) {
        if (tracks.groups.isEmpty()) return
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val msg = when {
            tracks.groups.none { it.type == C.TRACK_TYPE_VIDEO } -> return
            audio.isEmpty() -> "Bu yayında ses parçası yok"
            audio.none { g -> (0 until g.length).any { g.isTrackSupported(it) } } ->
                "Ses biçimi bu cihazda çözülemiyor (${audio.first().getTrackFormat(0).sampleMimeType ?: "?"})"
            else -> return
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun trackName(f: androidx.media3.common.Format, kind: String): String =
        f.label ?: f.language?.let { Locale(it).displayLanguage.replaceFirstChar { c -> c.uppercase() } } ?: kind

    /** Ses dili / altyazı seçimi (altyazıda "Kapalı" seçeneği de var) */
    private fun pickTrack(anchor: View, type: Int, kind: String) {
        val p = player ?: return
        val groups: List<Tracks.Group> = p.currentTracks.groups.filter { it.type == type }
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        var checked = -1
        if (type == C.TRACK_TYPE_TEXT) {
            if (groups.none { it.isSelected }) checked = 0
            opts += "Kapalı" to {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
            }
        }
        groups.forEach { g ->
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                if (g.isTrackSelected(i) && checked < 0) checked = opts.size
                opts += trackName(g.getTrackFormat(i), "$kind ${opts.size + 1}") to {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                }
            }
        }
        popupMenu(anchor, kind, opts, checked)
    }

    private fun pickSpeed(anchor: View) {
        val p = player ?: return
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val cur = speeds.indexOfFirst { it == p.playbackParameters.speed }
        popupMenu(anchor, "Oynatma hızı", speeds.map { s -> "${s}x" to { p.setPlaybackSpeed(s) } }, checked = cur)
    }

    /** Sabit oranda (16:9, 4:3...) görüntü alanı o orana göre ekrana ortalanır ve görüntü bu alana yayılır */
    private fun applyAspect() {
        val a = Settings.aspect
        // Yalnızca görüntü alanı boyutlanır; oynatıcı paneli (alt bar) tam genişlikte kalır
        val frame = view.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        val lp = frame.layoutParams as android.widget.FrameLayout.LayoutParams
        val parts = a.split(':').mapNotNull { it.toFloatOrNull() }
        if (parts.size == 2 && parts[1] > 0) {
            val r = parts[0] / parts[1]
            val w = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            if (w.toFloat() / h > r) { lp.height = h; lp.width = (h * r).toInt() }
            else { lp.width = w; lp.height = (w / r).toInt() }
            lp.gravity = android.view.Gravity.CENTER
            view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
        } else {
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT; lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            view.resizeMode = when (a) {
                "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }
        frame.layoutParams = lp
        findViewById<TextView>(R.id.btnAspect).text = if (a == "fit") "⤢" else "⤢ ${aspects.first { it.first == a }.second.substringBefore(' ')}"
        refreshBottomBar()
    }

    // ---------- Sonraki bölüm: alt bar düğmesi + bitişe yakın geri sayımlı kart ----------

    /** Dizide sezondaki bir sonraki bölüm (yoksa null) */
    private val nextEpisode: Item?
        get() = current?.takeIf { it.kind == Kind.EPISODE }
            ?.let { Session.queue.getOrNull(Session.queueIndex + 1) }?.takeIf { it.kind == Kind.EPISODE && it.url != null }

    /** Kullanıcı kartta "İptal" dedi: bu bölümün sonunda otomatik geçilmez */
    private var nextCancelled = false
    private val nextCard by lazy { findViewById<View>(R.id.nextCard) }
    private val nextCardVisible get() = nextCard.visibility == View.VISIBLE

    /** Kart, bölümün son bu kadar saniyesinde çıkar ve sıfıra kadar sayar */
    private val countdownSec = 15

    private val nextTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            val next = nextEpisode ?: return
            handler.postDelayed(this, 500)
            val dur = p.duration
            if (dur <= 0 || dur == C.TIME_UNSET || dur < 3 * 60_000) return // süre bilinmiyor / çok kısa
            val left = ((dur - p.currentPosition) / 1000).toInt()
            when {
                nextCancelled -> { if (left > countdownSec + 5) nextCancelled = false } // geri sarıldıysa yeniden sun
                left in 0..countdownSec && p.isPlaying -> showNextCard(next, left)
                left > countdownSec && nextCardVisible -> hideNextCard()
            }
        }
    }

    private fun showNextCard(next: Item, left: Int) {
        val first = !nextCardVisible
        if (first) {
            findViewById<TextView>(R.id.nextTitle).text = next.name
            findViewById<ImageView>(R.id.nextPoster).load(next.logo ?: current?.logo)
            findViewById<android.widget.ProgressBar>(R.id.nextProgress).max = countdownSec
            findViewById<View>(R.id.nextPlay).setOnClickListener { playNextEpisode() }
            findViewById<View>(R.id.nextCancel).setOnClickListener { nextCancelled = true; hideNextCard() }
            nextCard.visibility = View.VISIBLE
            view.hideController()
        }
        findViewById<TextView>(R.id.nextCount).text = "Sonraki bölüm  •  $left sn içinde başlıyor"
        findViewById<android.widget.ProgressBar>(R.id.nextProgress).progress = countdownSec - left
        if (first) findViewById<View>(R.id.nextPlay).requestFocus()
        if (left <= 0) playNextEpisode()
    }

    private fun hideNextCard() {
        if (nextCard.visibility != View.VISIBLE) return
        nextCard.visibility = View.GONE
        view.requestFocus()
    }

    private fun playNextEpisode() {
        if (nextEpisode == null) return
        hideNextCard()
        saveProgress()
        Session.queueIndex++
        retries = 0
        play()
    }

    // ---------- Oynatıcı alt barı: Görüntü oranı / Ses / Altyazı / Hız (⚙ yerine) ----------

    private var barAspect: TextView? = null
    private var barAudio: TextView? = null
    private var barText: TextView? = null
    private var barSpeed: TextView? = null
    private var barNext: TextView? = null

    private fun setupBottomBar() {
        val bar = view.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_basic_controls) ?: return
        view.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.visibility = View.GONE
        view.setShowSubtitleButton(false)
        val dp = resources.displayMetrics.density
        fun btn(onClick: (View) -> Unit) = TextView(this).apply {
            textSize = 15f; setTextColor(0xFFE8ECF8.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            setBackgroundResource(R.drawable.bg_item)
            isFocusable = true; isClickable = true
            setOnClickListener { onClick(it) }
            Ui.roomy(this)
        }.also {
            bar.addView(it, bar.childCount, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (6 * dp).toInt(); gravity = android.view.Gravity.CENTER_VERTICAL })
        }
        barAudio = btn { pickTrack(it, C.TRACK_TYPE_AUDIO, "Ses") }
        barText = btn { pickTrack(it, C.TRACK_TYPE_TEXT, "Altyazı") }
        barSpeed = btn { pickSpeed(it) }
        barAspect = btn { cycleResize(it) }
        barNext = btn { playNextEpisode() }
        refreshBottomBar()
    }

    /** Düğme yazıları seçili değeri gösterir; parçası olmayan düğmeler gizlenir */
    private fun refreshBottomBar() {
        val p = player
        val groups = p?.currentTracks?.groups ?: emptyList()
        val audio = groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val subs = groups.filter { it.type == C.TRACK_TYPE_TEXT }
        barAspect?.text = "⤢  ${aspects.first { it.first == Settings.aspect }.second.substringBefore(" (")}"
        barAudio?.apply {
            visibility = if (audio.sumOf { it.length } > 1) View.VISIBLE else View.GONE
            val cur = audio.flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it) } }.firstOrNull()
            text = Icons.text(context, R.drawable.ic_volume, cur?.let { trackName(it, "Ses") } ?: "Ses")
        }
        barText?.apply {
            visibility = if (subs.isNotEmpty()) View.VISIBLE else View.GONE
            text = "CC  ${if (subs.any { it.isSelected }) "Altyazı açık" else "Altyazı kapalı"}"
        }
        barNext?.apply {
            val next = nextEpisode
            visibility = if (next != null) View.VISIBLE else View.GONE
            text = Icons.text(context, R.drawable.ic_next, "Sonraki bölüm")
        }
        barSpeed?.apply {
            visibility = if (isLive) View.GONE else View.VISIBLE
            text = Icons.text(context, R.drawable.ic_clock, "${p?.playbackParameters?.speed ?: 1f}x")
        }
    }

    // ---------- Dokunma (canlı yayın): dokun = düğmeler, yukarı/aşağı kaydır = kanal, sağa kaydır = kanal listesi ----------

    /** Ekrana hiç dokunuldu mu: kumanda kullanımı seçili olsa da liste düğmeleri görünsün */
    private var touched = false
    private val zapHint get() = if (Ui.touch || touched) "Kanal değiştirmek için yukarı/aşağı kaydırın" else "Yukarı/Aşağı ile kanal değiştirin"

    private val gestures by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent) = onTap(e)
            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float) = a != null && onSwipe(a, b)
        })
    }

    private fun MotionEvent.on(v: View): Boolean {
        if (!v.isShown) return false
        val loc = IntArray(2); v.getLocationInWindow(loc)
        return x >= loc[0] && x < loc[0] + v.width && y >= loc[1] && y < loc[1] + v.height
    }

    /** @return true: dokunuş burada kullanıldı, alttaki düğmelere gitmez */
    private fun onTap(e: MotionEvent): Boolean {
        if (panelVisible) return if (e.on(channelPanel)) false else { hideChannelPanel(); true }
        // Panel açıkken dokunuş oynatıcınındır (düğmeler; boş yer paneli kapatır)
        if (!isLive || nextCardVisible || view.isControllerFullyVisible || e.on(overlay)) return false
        showLiveController()
        return true
    }

    private fun onSwipe(a: MotionEvent, b: MotionEvent): Boolean {
        if (!isLive) return false
        val dp = resources.displayMetrics.density
        // Ekranın üst/alt kenarından başlayan hareket sistemindir (bildirim, gezinme çubuğu)
        if (a.y < 24 * dp || a.y > window.decorView.height - 24 * dp) return false
        val s = Swipe.of(b.x - a.x, b.y - a.y, 60 * dp) ?: return false
        if (panelVisible) {
            when (s) {
                Swipe.LEFT -> if (catsVisible) hidePanelCategories() else hideChannelPanel()
                Swipe.RIGHT -> if (!catsVisible) showPanelCategories()
                else -> return false // liste kayar
            }
            return true
        }
        if (a.on(overlay)) return false
        when (s) {
            Swipe.UP -> zap(+1) // kumandadaki CH+ / CH- ile aynı yön
            Swipe.DOWN -> zap(-1)
            Swipe.RIGHT -> showChannelPanel()
            Swipe.LEFT -> return false
        }
        return true
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) touched = true
        if (panelVisible) bumpPanelTimer()
        if (gestures.onTouchEvent(ev) && ev.actionMasked == MotionEvent.ACTION_UP) {
            // Hareket kullanıldı: altındaki görünüm basılmış sayılmasın
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Canlı yayında oynatıcı paneli (oynat/duraklat, ses, altyazı); üst bilgi çubuğu da onunla gelir */
    private fun showLiveController() {
        view.useController = true
        view.controllerShowTimeoutMs = 8000
        view.showController()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Kanal listesi açıkken: CH± kanalı değiştirir, yukarı/aşağı yalnızca listede gezer, OK seçileni açar
        if (panelVisible) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                bumpPanelTimer()
                when (event.keyCode) {
                    KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { channelKey(+1); return true }  // CH+ = sonraki kanal
                    KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { channelKey(-1); return true }  // CH- = önceki kanal
                    // Sol: kategorileri aç / kategorilere geç.  Sağ: kategorilerden kanal listesine geç
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!catsVisible) showPanelCategories()
                        else if (!rvPanelCats.hasFocus()) {
                            focusRow(rvPanelCats, panelCatAdapter.items.indexOfFirst { it.id == panelCatAdapter.selectedId }.coerceAtLeast(0))
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (catsVisible && rvPanelCats.hasFocus()) focusChannelsFromCats()
                        return true
                    }
                    KeyEvent.KEYCODE_MENU -> { hideChannelPanel(); return true }
                }
            }
            return super.dispatchKeyEvent(event)
        }
        // Sonraki bölüm kartı açıkken Geri: kartı kapat (otomatik geçiş iptal), oynatıcıdan çıkma
        if (nextCardVisible && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) { nextCancelled = true; hideNextCard() }
            return true
        }
        // Kaydırma çubuğu: tek basış 10 sn; basılı tutulunca adım giderek büyür (30 sn, 1 dk, 2 dk)
        if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            (currentFocus as? androidx.media3.ui.DefaultTimeBar)?.setKeyTimeIncrement(when {
                event.repeatCount < 10 -> 10_000L
                event.repeatCount < 30 -> 30_000L
                event.repeatCount < 60 -> 60_000L
                else -> 120_000L
            })
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            val controllerHidden = !view.isControllerFullyVisible
            // Canlı yayında kontrol paneli açıkken Geri: yalnızca paneli kapat
            if (event.keyCode == KeyEvent.KEYCODE_BACK && isLive && view.isControllerFullyVisible) {
                view.hideController(); return true
            }
            when (event.keyCode) {
                // CH/PRG ±: liste açılmadan kanalı değiştir
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { channelKey(+1); return true }  // CH+ = sonraki kanal
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { channelKey(-1); return true }  // CH- = önceki kanal
                KeyEvent.KEYCODE_DPAD_UP -> if (isLive && controllerHidden) { zap(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (isLive && controllerHidden) { zap(+1); return true }
                // Canlı yayında Sol: kanal listesi (ikinci Sol kategoriler)
                KeyEvent.KEYCODE_DPAD_LEFT -> if (isLive && controllerHidden) {
                    if (Session.queue.size > 1) showChannelPanel() else showOverlay(true)
                    return true
                }
                // Sağ: oynatıcı kontrol paneli (oynat/duraklat, ayarlar). Panel açıkken sağ/sol düğmeler arasında gezer.
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (isLive && controllerHidden) {
                    showLiveController()
                    view.post { view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus() }
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    // Menü tuşu: oynatıcı panelini aç, odak alt bardaki Görüntü oranı düğmesine
                    view.useController = true; view.showController()
                    view.post { barAspect?.requestFocus() }; return true
                }
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> if (isLive) { onDigit(event.keyCode - KeyEvent.KEYCODE_0); return true }
                KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> { showOverlay(true); return true }
                // Canlı yayında OK: şeffaf kanal listesini aç (tek kanal varsa bilgi çubuğunu göster).
                // Önizleme ekranına dönüş Geri tuşuyla.
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (isLive && controllerHidden) {
                    if (Session.queue.size > 1) showChannelPanel() else showOverlay(true)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun saveProgress() {
        val p = player ?: return
        val item = current ?: return
        val url = p.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
        if (item.kind == Kind.LIVE) return
        val dur = p.duration
        val pos = p.currentPosition
        // Sona yakınsa sıfırla
        store.setPosition(url, if (dur > 0 && pos > dur - 60_000) 0 else pos)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= 28) window.attributes.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onPause() {
        super.onPause()
        saveProgress()
        val p = player
        if (p != null && isFinishing && isLive) {
            // Geri ile önizlemeye dönülüyor: yayın kesilmeden önizlemede sürsün
            handler.removeCallbacksAndMessages(null)
            p.removeListener(playerListener)
            quiet.detach(p)
            view.player = null
            player = null
            Players.give(p)
            return
        }
        p?.pause()
    }

    override fun onResume() {
        super.onResume()
        player?.playWhenReady = true
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }
}

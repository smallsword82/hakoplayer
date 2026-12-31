package com.hako.player

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.load
import java.util.Date
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeActivity : AppCompatActivity() {
    private enum class Section { LIVE, MOVIE, SERIES, FAV, RECENT }

    private lateinit var store: Store
    private lateinit var src: Source
    private lateinit var pl: Playlist
    private lateinit var rvCats: RecyclerView
    private lateinit var rvItems: RecyclerView
    private lateinit var tvTitle: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var progress: ProgressBar
    private lateinit var etSearch: EditText
    private val catAdapter = CategoryAdapter(
        isLocked = { it.id != "*" && it.id in lockedIds },
        onLong = { toggleCategoryLock(it) },
    ) { selectCategory(it) }
    /** Bu bölümde kilitli kategori id'leri (PIN girilince boşalır) */
    private var lockedIds: Set<String> = emptySet()
    private var sectionCats: List<Category> = emptyList()
    private lateinit var listAdapter: ItemAdapter
    private lateinit var gridAdapter: ItemAdapter

    private var section = Section.LIVE
    private var allItems: List<Item> = emptyList()
    private var shown: List<Item> = emptyList()
    private var currentCat: Category? = null
    private var loadJob: Job? = null
    private var filterJob: Job? = null
    /** Kategoriye göre önceden gruplanmış öğeler (her tıklamada tüm listeyi taramamak için) */
    private var byCat: Map<String, List<Item>> = emptyMap()
    /** Favori anahtarları bellekte; her satır çiziminde diskten okunmaz */
    private val favKeys = HashSet<String>()
    // Canlı TV önizleme (yalnızca yatay düzende var; dikeyde null)
    private var previewPanel: View? = null
    private var previewView: PlayerView? = null
    private var quiet: QuietSwitch? = null
    private var previewPlayer: ExoPlayer? = null
    private var previewItem: Item? = null
    private val previewRetry = LiveRetry()
    private val retryPreview = Runnable { previewPlayer?.let { it.prepare(); it.playWhenReady = true } }
    private var previewEpgJob: Job? = null
    private var resumePreview: Runnable? = null
    private var focusCatsOnLoad = false
    /** Sağda canlı önizleme paneli gösterilen bölümler */
    private val previewSections = setOf(Section.LIVE, Section.FAV, Section.RECENT)
    private val navIds = mapOf(
        Section.LIVE to R.id.navLive, Section.MOVIE to R.id.navMovie, Section.SERIES to R.id.navSeries,
        Section.FAV to R.id.navFav, Section.RECENT to R.id.navRecent,
    )

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val s = Session.source; val p = Session.playlist
        if (s == null || p == null) { finish(); return }
        // Harici program rehberi: Türkiye (ve seçilen ülkeler) arka planda hazırlansın
        lifecycleScope.launch { ExtEpg.preload() }
        src = s; pl = p
        setContentView(R.layout.activity_home)
        store = Store(this)

        rvCats = findViewById(R.id.rvCategories)
        rvItems = findViewById(R.id.rvItems)
        tvTitle = findViewById(R.id.tvTitle)
        tvEmpty = findViewById(R.id.tvEmpty)
        progress = findViewById(R.id.progress)
        etSearch = findViewById(R.id.etSearch)

        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        catAdapter.horizontal = portrait
        rvCats.layoutManager = LinearLayoutManager(this,
            if (portrait) RecyclerView.HORIZONTAL else RecyclerView.VERTICAL, false)
        rvCats.adapter = catAdapter
        rvItems.setItemViewCacheSize(24)
        // Satır güncellenirken yeni görünüm oluşturulmasın (kumanda odağı yerinde kalsın)
        (rvCats.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        (rvItems.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        reloadFavKeys()
        val fav: (Item) -> Boolean = { it.key in favKeys }
        listAdapter = ItemAdapter(false, fav, ::open, ::toggleFav)
        gridAdapter = ItemAdapter(true, fav, ::open, ::toggleFav)

        navIds.forEach { (sec, id) -> findViewById<View>(id).setOnClickListener { showSection(sec) } }
        findViewById<View>(R.id.navBack).let {
            it.setOnClickListener { finish() } // ana sayfaya dön
            if (Ui.touch) it.visibility = View.GONE // yerine Geri düğmesi görünür, ikisi aynı işi yapar
        }
        findViewById<View>(R.id.navGuide).setOnClickListener { openGuide() }
        findViewById<View>(R.id.navSort).setOnClickListener { pickSort() }
        findViewById<View>(R.id.navReload).setOnClickListener {
            src.clearCache(); showSection(section)
            Toast.makeText(this, "Liste yenileniyor…", Toast.LENGTH_SHORT).show()
        }

        previewPanel = findViewById(R.id.previewPanel)
        previewView = findViewById(R.id.previewView)
        quiet = previewView?.let { QuietSwitch(it, 1500) }
        findViewById<View?>(R.id.previewBox)?.let { box ->
            // 16:9 önizleme alanı; panel genişleyince (Favoriler / Son İzlenen) altta EPG'ye yer kalsın
            box.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
                val panelH = previewPanel?.height ?: 0
                val h = ((r - l) * 9 / 16).let { if (panelH > 0) minOf(it, (panelH * 0.58f).toInt()) else it }
                if (h > 0 && v.layoutParams.height != h) v.post { v.layoutParams = v.layoutParams.apply { height = h } }
            }
        }
        findViewById<View?>(R.id.btnFullscreen)?.setOnClickListener { previewItem?.let { goFullscreen(it) } }
        findViewById<View?>(R.id.btnPreviewFav)?.setOnClickListener {
            previewItem?.let { toggleFav(it, shown.indexOfFirst { s -> s.key == it.key }); updatePreviewFav() }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(e: Editable?) = applyFilter(debounce = true)
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        lifecycleScope.launch {
            findViewById<TextView>(R.id.tvAccount).text = try { src.accountInfo() } catch (e: Exception) { pl.name }
        }
        val start = intent.getStringExtra("section")?.let { runCatching { Section.valueOf(it) }.getOrNull() } ?: Section.LIVE
        resumeLive = intent.getBooleanExtra("resume_live", false)
        // Yatay (TV) düzende liste yüklenince odak ilk kategoriye geçsin
        focusCatsOnLoad = !portrait && !resumeLive && !(start == Section.LIVE && Settings.liveEntry == "channel")
        findViewById<View>(navIds.getValue(start)).requestFocus()
        showSection(start)
    }

    private fun reloadFavKeys() {
        favKeys.clear(); store.favorites(pl.id).forEach { favKeys += it.key }
    }

    override fun onResume() {
        super.onResume()
        reloadFavKeys()
        computeLocks()
        // Tam ekrandan dönünce, orada en son açılan kanal önizlemede devam etsin.
        // Tam ekran oynatıcı bağlantısını kapatana kadar kısa bekle (tek bağlantılı hesaplar).
        if (previewItem != null && section in previewSections) {
            val back = Session.queue.getOrNull(Session.queueIndex)?.takeIf { it.kind == Kind.LIVE } ?: previewItem
            // Tam ekran oynatıcısı devredildiyse aynı yayın kesilmeden önizlemede sürer
            val adopt = Players.take(back?.url)
            resumePreview = Runnable {
                back ?: return@Runnable
                startPreview(back, adopt = adopt)
                // Odağı oynayan kanala taşı
                val pos = shown.indexOfFirst { it.key == back.key }
                if (pos >= 0 && rvItems.hasFocus()) {
                    rvItems.scrollToPosition(pos)
                    rvItems.post { rvItems.layoutManager?.findViewByPosition(pos)?.requestFocus() }
                }
            }.also { if (adopt != null) it.run() else rvItems.postDelayed(it, 700) }
        } else if (!resumeLive) Players.take(null) // kullanılmayan devredilmiş oynatıcıyı bırak
        // Favori yıldızları / son izlenenler güncel olsun
        if (section == Section.FAV || section == Section.RECENT) {
            // Liste yenilenir ama seçili kategori (ör. TR-HABER) korunur
            val keep = currentCat?.id
            showSection(section)
            catAdapter.items.firstOrNull { it.id == keep }?.let { selectCategory(it) }
        }
        else rvItems.adapter?.let { it.notifyItemRangeChanged(0, it.itemCount) }
    }

    override fun onPause() {
        super.onPause()
        resumePreview?.let { rvItems.removeCallbacks(it) }
        releasePreview()
    }

    override fun onDestroy() {
        releasePreview()
        super.onDestroy()
    }

    /** Program rehberi: Canlı TV'deyse açık kategori ve önizlemedeki kanalla açılır */
    private fun openGuide() {
        val i = Intent(this, GuideActivity::class.java)
        if (section == Section.LIVE) {
            currentCat?.id?.takeIf { it != "*" }?.let { i.putExtra("cat", it) }
            previewItem?.let { p -> i.putExtra("cat", p.categoryId).putExtra("key", p.key) }
        }
        startActivity(i)
    }

    /** Kategorilerden sağa geçince odak karşıdaki satıra değil listenin başına gitsin */
    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        // Kumandadaki Rehber / EPG tuşu
        if (e.keyCode == android.view.KeyEvent.KEYCODE_GUIDE) {
            if (e.action == android.view.KeyEvent.ACTION_UP) openGuide()
            return true
        }
        if (e.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT && rvCats.hasFocus()
            && rvItems.visibility == View.VISIBLE && (rvItems.adapter?.itemCount ?: 0) > 0) {
            if (e.action == android.view.KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                rvItems.scrollToPosition(0)
                focusFirstItem(10)
            }
            return true
        }
        if (e.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && e.action == android.view.KeyEvent.ACTION_DOWN
            && resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT
            && listDown(if (rvCats.hasFocus()) rvCats else rvItems)) return true
        return super.dispatchKeyEvent(e)
    }

    /** Liste/ızgarada aşağı: son satırda seçim yerinde kalır, başka bölüme atlamaz. true = tuş burada işlendi */
    private fun listDown(rv: RecyclerView): Boolean {
        val pos = rv.focusedChild?.let { rv.getChildAdapterPosition(it) } ?: return false
        val count = rv.adapter?.itemCount ?: 0
        if (pos == RecyclerView.NO_POSITION || count == 0) return false
        val span = (rv.layoutManager as? androidx.recyclerview.widget.GridLayoutManager)?.spanCount ?: 1
        if (pos / span == (count - 1) / span) return true
        val next = (pos + span).coerceAtMost(count - 1) // son satır eksikse son öğe
        val v = rv.layoutManager?.findViewByPosition(next)
        if (v != null && pos + span < count) return false
        // Tuş basılı tutulunca sıradaki satır henüz çizilmemiş olabilir: önce getir, sonra seç
        if (v != null) v.requestFocus() else {
            rv.scrollToPosition(next)
            rv.post { rv.layoutManager?.findViewByPosition(next)?.requestFocus() }
        }
        return true
    }

    private fun focusFirstItem(tries: Int) {
        rvItems.post {
            val v = rvItems.layoutManager?.findViewByPosition(0)
            if (v != null) v.requestFocus() else if (tries > 0) rvItems.postDelayed({ focusFirstItem(tries - 1) }, 50)
        }
    }

    /** Satırlar çizilene kadar kısa aralıklarla dener */
    private fun focusFirstCategory(tries: Int) {
        rvCats.postDelayed({
            val v = rvCats.layoutManager?.findViewByPosition(0)
            if (v != null) v.requestFocus() else if (tries > 0) focusFirstCategory(tries - 1)
        }, 100)
    }

    // ---------- Canlı TV önizleme ----------

    /** Önizlemede yayın oynarken cihaz uyku moduna geçmesin (Fire TV ~20 dk tuşa basılmazsa uyur) */
    private fun keepAwake(on: Boolean) {
        if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private val previewListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = keepAwake(isPlaying)
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                previewRetry.reset()
                findViewById<View>(R.id.tvPreviewMsg).visibility = View.GONE
            }
            // Sunucu bağlantıyı kesti: canlı yayına yeniden bağlan (görüntü donmasın)
            if (state == Player.STATE_ENDED && previewItem?.kind == Kind.LIVE) previewPlayer?.let { if (!Players.onLiveEnded(it, previewItem?.url)) findViewById<TextView>(R.id.tvPreviewMsg).apply { text = "Yayın kesildi"; visibility = View.VISIBLE } }
        }
        override fun onPlayerError(error: PlaybackException) {
            val p = previewPlayer ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                p.seekToDefaultPosition(); p.prepare(); return
            }
            previewRetry.next(error)?.let { wait ->
                if (previewRetry.slow) findViewById<TextView>(R.id.tvPreviewMsg).apply { text = LiveRetry.WAITING; visibility = View.VISIBLE }
                rvItems.removeCallbacks(retryPreview)
                rvItems.postDelayed(retryPreview, wait)
                return
            }
            findViewById<TextView>(R.id.tvPreviewMsg).apply {
                text = "Oynatılamadı (${error.errorCodeName})"; visibility = View.VISIBLE
            }
        }
    }

    /** adopt: tam ekrandan devralınan, zaten oynayan oynatıcı */
    private fun ensurePreviewPlayer(adopt: ExoPlayer? = null): ExoPlayer? {
        val pv = previewView ?: return null
        previewPlayer?.let { if (adopt == null || it === adopt) return it; releasePreview() }
        return (adopt ?: Players.build(this, live = true)).also { p ->
            pv.player = p
            p.addListener(previewListener)
            quiet?.attach(p)
            previewPlayer = p
            keepAwake(p.isPlaying) // devralınan oynatıcı zaten oynuyor olabilir
        }
    }

    /** record = false: kendiliğinden açılan önizleme son izlenenlere yazılmaz */
    private fun startPreview(item: Item, record: Boolean = true, adopt: ExoPlayer? = null) {
        val url = item.url ?: return
        val p = ensurePreviewPlayer(adopt) ?: return
        if (previewItem?.let { Parental.isAdultItem(it) } == true) quiet?.dropFrame()
        previewItem = item
        previewRetry.reset()
        rvItems.removeCallbacks(retryPreview)
        listAdapter.activeKey = item.key
        // Tam ekranda kanal değiştirme bu listeyi kullanır
        val q = shown.filter { it.kind == Kind.LIVE && it.url != null }
        Session.queue = q
        Session.queueIndex = q.indexOfFirst { it.key == item.key }.coerceAtLeast(0)

        if (adopt != null) Players.revive(p) // yayın sürüyor: yeniden bağlanma yok
        else {
            // stop() çağrılmaz: çözücü açık kalır, kanal daha hızlı açılır (eski bağlantı yine hemen kapanır)
            p.setMediaItem(Players.mediaItem(url))
            p.prepare()
            p.playWhenReady = true
        }

        findViewById<TextView>(R.id.tvPreviewMsg).apply { text = ""; visibility = View.GONE }
        findViewById<TextView>(R.id.tvPreviewName).text = item.name
        findViewById<ImageView>(R.id.ivPreviewLogo).apply {
            if (item.logo != null) { visibility = View.VISIBLE; load(item.logo) } else visibility = View.GONE
        }
        findViewById<View>(R.id.previewButtons).visibility = View.VISIBLE
        updatePreviewFav()
        if (record) Session.playlist?.let { store.addRecent(it.id, item) }

        val ep = findViewById<TextView>(R.id.tvPreviewEpg)
        ep.text = ""
        previewEpgJob?.cancel()
        previewEpgJob = lifecycleScope.launch {
            // Program bitince (en geç dakikada bir) liste yenilenir: "▶ şu an" hep güncel kalır
            while (true) {
                val list = try { ExtEpg.shortEpg(item, 4) } catch (_: Exception) { emptyList() }
                if (list.isEmpty()) { ep.text = "Program bilgisi yok"; return@launch }
                val f = Settings.timeFormat()
                // Her program tek satır: saat aralığı + ad. Oynayan program beyaz ve ▶ ile işaretli.
                val now = System.currentTimeMillis()
                val sb = android.text.SpannableStringBuilder()
                list.take(4).forEachIndexed { i, e ->
                    if (i > 0) sb.append('\n')
                    val live = e.start <= now && now < e.end
                    val title = if (e.title.length > 42) e.title.take(41).trimEnd() + "…" else e.title
                    val from = sb.length
                    sb.append(if (live) "▶ " else "    ").append(f.format(Date(e.start))).append("  ").append(title)
                    if (live) {
                        sb.setSpan(android.text.style.ForegroundColorSpan(0xFFFFFFFF.toInt()), from, sb.length, 0)
                        sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), from, sb.length, 0)
                    }
                }
                ep.text = sb
                val nextChange = list.firstOrNull { it.end > now }?.end ?: (now + 60_000)
                kotlinx.coroutines.delay((nextChange - now + 1_000).coerceIn(5_000, 60_000))
            }
        }
    }

    private fun updatePreviewFav() {
        val it = previewItem ?: return
        findViewById<Button>(R.id.btnPreviewFav).text =
            if (it.key in favKeys) "★ Favorilerden çıkar" else "☆ Favorilere ekle"
    }

    /** Oynatıcıyı bırakır (bağlantı kapanır); önizlenen kanal hatırlanır */
    private fun releasePreview() {
        previewEpgJob?.cancel()
        rvItems.removeCallbacks(retryPreview)
        previewPlayer?.let { it.removeListener(previewListener); quiet?.detach(it); it.release() }
        previewPlayer = null
        previewView?.player = null
        keepAwake(false)
    }

    /** Önizleme panelini tamamen kapatır (başka bölüme geçince) */
    private fun clearPreview() {
        releasePreview()
        previewItem = null
        listAdapter.activeKey = null
        findViewById<View?>(R.id.previewButtons)?.visibility = View.GONE
        findViewById<TextView?>(R.id.tvPreviewName)?.text = ""
        findViewById<TextView?>(R.id.tvPreviewEpg)?.text = ""
        findViewById<View?>(R.id.ivPreviewLogo)?.visibility = View.GONE
        findViewById<TextView?>(R.id.tvPreviewMsg)?.apply {
            text = "Önizlemek için bir kanal seçin\nTekrar OK: tam ekran"; visibility = View.VISIBLE
        }
    }

    private fun goFullscreen(item: Item) {
        val p = previewPlayer
        if (p != null && item.kind == Kind.LIVE && previewItem?.key == item.key) {
            // Aynı kanal: oynatıcı tam ekrana devredilir, yayın kesilmez
            previewEpgJob?.cancel()
            p.removeListener(previewListener)
            quiet?.detach(p)
            previewView?.player = null
            previewPlayer = null
            keepAwake(false)
            Players.give(p)
        } else releasePreview() // tek bağlantı hakkı olan hesaplar için önizlemeyi önce kapat
        val q = shown.filter { it.kind == item.kind && it.url != null }
        Session.queue = q
        Session.queueIndex = q.indexOfFirst { it.key == item.key }.coerceAtLeast(0)
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    /** Üst bardaki sıralama düğmesi yalnızca Filmler ve Diziler'de görünür, seçili sıralamayı yazar */
    private fun updateSortTab() {
        val tab = findViewById<TextView>(R.id.navSort)
        val on = section == Section.MOVIE || section == Section.SERIES
        tab.visibility = if (on) View.VISIBLE else View.GONE
        if (on) tab.text = "⇅ " + when (Settings.sortOf(kindOf(section))) {
            "rating" -> "Puan"; "added" -> "Yeni"; "az" -> "A-Z"; "za" -> "Z-A"; else -> "Sırala"
        }
    }

    /** Sıralama seçimi: liste yeniden indirilmez, açık kategori korunur */
    private fun pickSort() {
        if (section != Section.MOVIE && section != Section.SERIES) return
        val kind = kindOf(section)
        val cur = Settings.sortOf(kind)
        val opts = Sorts.options
        AlertDialog.Builder(this).setTitle(if (kind == Kind.MOVIE) "Filmleri sırala" else "Dizileri sırala")
            .setSingleChoiceItems(opts.map { it.first }.toTypedArray(), opts.indexOfFirst { it.second == cur }) { d, i ->
                d.dismiss()
                val mode = opts[i].second
                if (mode == cur) return@setSingleChoiceItems
                Settings.setSort(kind, mode)
                updateSortTab()
                val sec = section
                lifecycleScope.launch {
                    // "Sunucu sırası" için asıl liste yeniden alınır (önbellekten, hızlı)
                    val base = if (mode == "server") (Session.source?.items(kind) ?: allItems) else allItems
                    val sorted = withContext(Dispatchers.Default) { Sorts.apply(base, mode) }
                    if (section != sec) return@launch
                    allItems = sorted
                    byCat = withContext(Dispatchers.Default) { sorted.groupBy { it.categoryId } }
                    val c = catAdapter.items.firstOrNull { it.id == catAdapter.selectedId } ?: catAdapter.items.firstOrNull()
                    c?.let { selectCategory(it) }
                }
            }.show()
    }

    private fun kindOf(sec: Section) = when (sec) {
        Section.LIVE -> Kind.LIVE; Section.MOVIE -> Kind.MOVIE; else -> Kind.SERIES
    }

    private fun showSection(sec: Section) {
        // Önizleme Canlı TV, Favoriler ve Son İzlenenler arasında geçişte sürer; diğer bölümlerde kapanır
        if (sec !in previewSections || previewItem?.let { Parental.isAdultItem(it) } == true) clearPreview()
        section = sec
        navIds.forEach { (s, id) -> findViewById<View>(id).isSelected = s == sec }
        previewPanel?.visibility = if (sec in previewSections) View.VISIBLE else View.GONE
        etSearch.setText("")
        loadJob?.cancel()
        tvTitle.text = when (sec) {
            Section.LIVE -> "Canlı TV"; Section.MOVIE -> "Filmler"; Section.SERIES -> "Diziler"
            Section.FAV -> "Favoriler"; Section.RECENT -> "Son İzlenenler"
        }

        val grid = sec == Section.MOVIE || sec == Section.SERIES
        updateSortTab()
        val landscape = resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT
        // Yatay düzen: film/dizide kategori kolonu dar, afişlere daha çok yer kalsın
        val catWeight = if (sec == Section.LIVE || sec == Section.RECENT) 0.58f else 0.36f
        // Favoriler'de kategori yok (yalnızca "Tümü"): sol kolon gizlenir. Son İzlenen kategorilere ayrılır.
        rvCats.visibility = if (sec == Section.FAV) View.GONE else View.VISIBLE
        val listWeight = if (sec == Section.LIVE) 0.92f else 0.85f
        if (landscape) (rvCats.layoutParams as? android.widget.LinearLayout.LayoutParams)?.let { lp ->
            if (lp.weight != catWeight) { lp.weight = catWeight; rvCats.layoutParams = lp }
        }
        if (grid) {
            val dp = resources.displayMetrics.run { widthPixels / density }
            // Liste alanı genişliği (dp): canlı TV dışındaki bölümlerde önizleme paneli gizli
            val listWidth = if (!landscape) dp else dp * listWeight / (catWeight + listWeight) - 16
            // TV'de satırda 5 afiş; telefonda ekran genişliğine göre
            val cols = if (landscape) 5 else (listWidth / 118).toInt().coerceAtLeast(2)
            rvItems.layoutManager = GridLayoutManager(this, cols)
            rvItems.adapter = gridAdapter
        } else {
            rvItems.layoutManager = LinearLayoutManager(this)
            rvItems.adapter = listAdapter
        }

        if (sec == Section.FAV || sec == Section.RECENT) {
            val hidden = Settings.hiddenCats(pl.id)
            allItems = (if (sec == Section.FAV) store.favorites(pl.id) else store.recents(pl.id))
                .filter { !Parental.isItemInHiddenCat(pl.id, it, hidden) }
            sectionCats = emptyList(); lockedIds = emptySet()
            if (sec == Section.RECENT) {
                // Son İzlenen: Tümü + Canlı TV / Filmler / Diziler (her biri ayrı, son 10 kayıt)
                val visible = if (Parental.unlocked) allItems else allItems.filter { !Parental.isItemLocked(pl.id, it) }
                val groups = LinkedHashMap<String, Pair<String, List<Item>>>()
                val kinds = listOf(Kind.LIVE to "Canlı TV", Kind.MOVIE to "Filmler", Kind.SERIES to "Diziler")
                for ((k, label) in kinds) visible.filter { it.kind == k || (k == Kind.SERIES && it.kind == Kind.EPISODE) }
                    .takeIf { it.isNotEmpty() }?.let { groups["k:${k.name}"] = label to it }
                byCat = groups.mapValues { it.value.second }
                catAdapter.items = listOf(Category("*", "Tümü", visible.size)) +
                    groups.map { (id, v) -> Category(id, v.first, v.second.size) }
            } else {
                byCat = emptyMap()
                catAdapter.items = listOf(Category("*", "Tümü", allItems.size))
            }
            selectCategory(catAdapter.items[0])
            return
        }

        progress.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        catAdapter.items = emptyList(); setShown(emptyList())
        loadJob = lifecycleScope.launch {
            try {
                val kind = kindOf(sec)
                val raw = src.items(kind)
                val items = withContext(Dispatchers.Default) {
                    if (kind == Kind.LIVE) { if (Settings.sortAz) raw.sortedBy { it.name.lowercase() } else raw }
                    else Sorts.apply(raw, Settings.sortOf(kind))
                }
                val allCats = src.categories(kind)
                Session.rememberCats(kind, allCats)
                val cats = allCats.filter { it.id == "*" || it.count > 0 }
                sectionCats = cats
                computeLocks(resetList = true)
                byCat = withContext(Dispatchers.Default) { items.groupBy { it.categoryId } }
                allItems = items
                progress.visibility = View.GONE
                catAdapter.items.firstOrNull()?.let { selectCategory(it) }
                if (focusCatsOnLoad) {
                    focusCatsOnLoad = false
                    focusFirstCategory(10)
                }
                // Ayar açıksa ilk kanal önizlemede başlasın (yetişkin/kilitli kanallar atlanır)
                if (sec == Section.LIVE && resumeLive) showResumedLive()
                else if (sec == Section.LIVE && previewItem == null && previewView != null) {
                    // Canlı TV'ye girince: ayarda seçilen kanal (kategorisiyle) ya da ilk kanal
                    val entry = if (Settings.liveEntry != "channel") null
                        else Settings.liveEntryChannel(pl.id)?.let { ch -> allItems.firstOrNull { it.key == ch.key } }
                            ?.takeIf { it.url != null && !Parental.isItemLocked(pl.id, it) }
                    if (entry != null) openInPreview(entry, null)
                    else if (Settings.liveEntry != "off") {
                        filterJob?.join() // "Tümü" listesi arka planda süzülüyorsa bitsin
                        shown.firstOrNull { it.url != null && !Parental.isAdultItem(it) && !Parental.isItemLocked(pl.id, it) }
                            ?.let { startPreview(it, record = false) }
                    }
                }
                prefetchOthers()
            } catch (e: Exception) {
                tvEmpty.text = "Yüklenemedi: ${e.message}"
                tvEmpty.visibility = View.VISIBLE
            } finally {
                progress.visibility = View.GONE
            }
        }
    }

    /** Kilitli kategorileri bir kez hesaplar (her satırda tekrar kontrol edilmez) */
    private fun computeLocks(resetList: Boolean = false) {
        if (section == Section.FAV || section == Section.RECENT) { lockedIds = emptySet(); return }
        val kind = kindOf(section)
        val hidden = Settings.hiddenCats(pl.id)
        // Kullanıcının gizlediği kategoriler PIN açık olsa bile "Tümü" ve aramadan da çıkarılır
        val hiddenIds = sectionCats.filter { it.id != "*" && Parental.catKey(kind, it.id) in hidden }.map { it.id }.toSet()
        lockedIds = hiddenIds + (if (Parental.unlocked) emptySet()
        else sectionCats.filter { it.id != "*" && Parental.isLocked(pl.id, kind, it.id, it.name) }.map { it.id })
        hideAdultItems = !Parental.unlocked && Settings.adultMode != "off"
        // Gizlenen kategoriler ve "Tamamen gizle" modundaki yetişkin kategoriler listede görünmez;
        // "Tümü" sayısı da gizlenenler kadar azalır
        val hiddenCount = sectionCats.filter { it.id in hiddenIds }.sumOf { it.count }
        val visible = sectionCats.filter { it.id == "*" || !Parental.isCatHidden(pl.id, kind, it.id, it.name, hidden) }
            .map { if (it.id == "*" && hiddenCount > 0) it.copy(count = (it.count - hiddenCount).coerceAtLeast(0)) else it }
        if (resetList || visible.size != catAdapter.items.size) catAdapter.items = visible
        else catAdapter.notifyItemRangeChanged(0, catAdapter.itemCount)
    }
    /** Sunucunun is_adult işaretlediği tekil kanallar "Tümü" ve aramada gizlenir */
    private var hideAdultItems = false

    /** Kategoriye uzun basınca kilitle / kilidi kaldır (PIN gerekir) */
    private fun toggleCategoryLock(c: Category) {
        if (c.id == "*" || section == Section.FAV || section == Section.RECENT) return
        val doIt = {
            val key = Parental.catKey(kindOf(section), c.id)
            val set = Settings.lockedCats(pl.id).toMutableSet()
            val nowLocked = if (key in set) { set -= key; false } else { set += key; true }
            Settings.setLockedCats(pl.id, set)
            if (nowLocked) Parental.unlocked = false
            computeLocks(); applyFilter()
            Toast.makeText(this, if (nowLocked) "${c.name} kilitlendi" else "${c.name} kilidi kaldırıldı", Toast.LENGTH_SHORT).show()
        }
        if (Parental.unlocked) doIt() else Parental.askPin(this, "Kategori kilidi") { computeLocks(); doIt() }
    }

    /** Açılış kanalından Geri ile gelindi: o kanalın kategorisi açılır, yayın önizlemede kesintisiz sürer */
    private var resumeLive = false

    private suspend fun showResumedLive() {
        resumeLive = false
        val cur = Session.queue.getOrNull(Session.queueIndex)?.takeIf { it.kind == Kind.LIVE && it.url != null }
            ?: run { Players.take(null); return }
        openInPreview(cur, Players.take(cur.url))
    }

    /** Kanalın kategorisini seçer, kanalı önizlemede açar ve imleci kanalın satırına taşır */
    private suspend fun openInPreview(cur: Item, adopt: ExoPlayer?) {
        catAdapter.items.firstOrNull { it.id == cur.categoryId }?.let { selectCategory(it) }
        filterJob?.join()
        focusCatsOnLoad = false
        startPreview(cur, record = false, adopt = adopt)
        val pos = shown.indexOfFirst { it.key == cur.key }
        if (pos >= 0) {
            rvItems.scrollToPosition(pos)
            rvItems.post { rvItems.layoutManager?.findViewByPosition(pos)?.requestFocus() }
        }
    }

    private fun selectCategory(c: Category) {
        if (c.id in lockedIds) {
            Parental.askPin(this, "${c.name} kilitli") { computeLocks(); selectCategory(c) }
            return
        }
        // Yetişkin kanal önizlemedeyken başka kategoriye geçilirse önizleme kapanır (adı/görüntüsü kalmasın)
        previewItem?.let { pi -> if (c.id != pi.categoryId && Parental.isAdultItem(pi)) clearPreview() }
        currentCat = c
        catAdapter.selectedId = c.id
        applyFilter()
        if (section != Section.FAV) tvTitle.text = if (section == Section.RECENT && c.id == "*") "Son İzlenenler" else c.name
    }

    /** Canlı TV açıldıktan sonra Film ve Dizi listelerini arka planda hazırla (sekme geçişi anında olsun) */
    private var prefetched = false
    private fun prefetchOthers() {
        if (prefetched) return
        prefetched = true
        lifecycleScope.launch {
            for (k in listOf(Kind.MOVIE, Kind.SERIES)) try { src.categories(k) } catch (_: Exception) { }
        }
    }

    private fun applyFilter(debounce: Boolean = false) {
        val q = etSearch.text.toString().trim()
        val c = currentCat
        filterJob?.cancel()
        val locked = lockedIds
        if (q.isEmpty()) {
            when {
                c != null && c.id != "*" -> setShown(byCat[c.id] ?: allItems.filter { it.categoryId == c.id })
                section == Section.FAV || section == Section.RECENT -> setShown(
                    if (Parental.unlocked) allItems else allItems.filter { !Parental.isItemLocked(pl.id, it) })
                locked.isEmpty() && !hideAdultItems -> setShown(allItems)
                else -> {
                    val src0 = allItems; val ha = hideAdultItems
                    filterJob = lifecycleScope.launch {
                        setShown(withContext(Dispatchers.Default) { src0.filter { it.categoryId !in locked && !(ha && it.adult) } })
                    }
                }
            }
            return
        }
        // Arama tüm kategorilerde (kilitliler hariç), arka planda ve yazma bitince (300 ms) yapılır
        val source = if (section == Section.FAV || section == Section.RECENT)
            allItems.filter { !Parental.isItemLocked(pl.id, it) }
        else if (locked.isEmpty() && !hideAdultItems) allItems
        else allItems.filter { it.categoryId !in locked && !(hideAdultItems && it.adult) }
        filterJob = lifecycleScope.launch {
            if (debounce) delay(300)
            val res = withContext(Dispatchers.Default) { source.filter { it.name.contains(q, ignoreCase = true) } }
            setShown(res)
        }
    }

    private fun setShown(list: List<Item>) {
        shown = list
        (rvItems.adapter as? ItemAdapter)?.items = list
        rvItems.scrollToPosition(0)
        if (progress.visibility != View.VISIBLE) {
            tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            if (list.isEmpty()) tvEmpty.text = when (section) {
                Section.FAV -> "Favori yok. Bir öğeye uzun basarak favoriye ekleyin."
                Section.RECENT -> "Henüz izlenen yok."
                else -> "Sonuç yok"
            }
        }
    }

    private fun open(item: Item, pos: Int) {
        if (item.kind == Kind.SERIES) {
            Session.seriesItem = item
            startActivity(Intent(this, SeriesActivity::class.java))
            return
        }
        // Canlı TV (yatay): ilk OK önizlemede açar, aynı kanala tekrar OK tam ekran yapar
        if (item.kind == Kind.LIVE && section in previewSections && previewView != null) {
            if (previewItem?.key == item.key && previewPlayer != null) goFullscreen(item) else startPreview(item)
            return
        }
        if (item.kind == Kind.MOVIE) { openMovie(item); return }
        goFullscreen(item)
    }

    /** Film: önce detay paneli (özet, oyuncular, devam et); oynatma sırası şimdiden hazırlanır */
    private fun openMovie(item: Item) {
        releasePreview() // tek bağlantı hakkı olan hesaplarda film açılabilsin
        val q = shown.filter { it.kind == Kind.MOVIE && it.url != null }
        Session.queue = q.ifEmpty { listOf(item) }
        Session.queueIndex = Session.queue.indexOfFirst { it.key == item.key }.coerceAtLeast(0)
        startActivity(Intent(this, MovieActivity::class.java))
    }

    private fun toggleFav(item: Item, pos: Int) {
        val added = store.toggleFav(pl.id, item)
        if (added) favKeys += item.key else favKeys -= item.key
        Toast.makeText(this, if (added) "Favorilere eklendi" else "Favorilerden çıkarıldı", Toast.LENGTH_SHORT).show()
        if (section == Section.FAV) showSection(Section.FAV)
        else if (pos >= 0) rvItems.adapter?.notifyItemChanged(pos)
        updatePreviewFav()
    }
}

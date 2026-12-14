package com.hako.player

import org.json.JSONObject

enum class Kind { LIVE, MOVIE, SERIES, EPISODE }

data class Playlist(
    val id: String,
    val name: String,
    val type: String,          // "xtream" | "m3u"
    val server: String = "",
    val user: String = "",
    val pass: String = "",
    val url: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("type", type)
        .put("server", server).put("user", user).put("pass", pass).put("url", url)

    companion object {
        fun from(o: JSONObject) = Playlist(
            o.getString("id"), o.optString("name"), o.optString("type"),
            o.optString("server"), o.optString("user"), o.optString("pass"), o.optString("url"),
        )
    }
}

data class Category(val id: String, val name: String, var count: Int = 0, var adult: Boolean = false)

data class Item(
    val id: String,
    val name: String,
    val logo: String?,
    val categoryId: String,
    val kind: Kind,
    val url: String?,          // dizi için null (bölümler ayrıca yüklenir)
    val epgId: String? = null,
    val num: Int = 0,
    val extra: String? = null, // puan / yıl vb.
    val adult: Boolean = false, // sunucu "is_adult" işareti
    val archive: Int = 0,       // geri izleme (catch-up) gün sayısı; 0 = yok
    val added: Long = 0,        // sunucuya eklenme zamanı (unix sn); film: added, dizi: last_modified
) {
    val key: String = "${kind.name}:$id"
    /** Sıralama için sayısal puan (yoksa -1) */
    val ratingValue: Double get() = extra?.replace(',', '.')?.toDoubleOrNull() ?: -1.0

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("logo", logo).put("cat", categoryId)
        .put("kind", kind.name).put("url", url).put("epg", epgId).put("num", num).put("extra", extra).put("adult", adult).put("arc", archive)
        .put("add", added)

    companion object {
        fun from(o: JSONObject) = Item(
            o.getString("id"), o.optString("name"), o.optString("logo").ifEmpty { null },
            o.optString("cat"), Kind.valueOf(o.optString("kind", "LIVE")),
            o.optString("url").ifEmpty { null }, o.optString("epg").ifEmpty { null },
            o.optInt("num"), o.optString("extra").ifEmpty { null }, o.optBoolean("adult"), o.optInt("arc"), o.optLong("add"),
        )
    }
}

/** Film/dizi listesi sıralaması: "server" | "rating" | "added" | "az" | "za" */
object Sorts {
    val options = listOf("Sunucu sırası" to "server", "★ Puana göre" to "rating", "🆕 Eklenme tarihine göre" to "added",
        "A'dan Z'ye" to "az", "Z'den A'ya" to "za")

    fun label(mode: String) = options.firstOrNull { it.second == mode }?.first ?: "Sunucu sırası"

    fun apply(list: List<Item>, mode: String): List<Item> {
        val tr = java.text.Collator.getInstance(java.util.Locale("tr")).apply { strength = java.text.Collator.PRIMARY }
        val byName = Comparator<Item> { a, b -> tr.compare(a.name, b.name) }
        return when (mode) {
            "rating" -> list.sortedWith(compareByDescending<Item> { it.ratingValue }.then(byName))
            "added" -> list.sortedByDescending { it.added } // eşitlerde sunucu sırası korunur
            "az" -> list.sortedWith(byName)
            "za" -> list.sortedWith(byName.reversed())
            else -> list
        }
    }
}

data class EpgEntry(val title: String, val start: Long, val end: Long, val desc: String)

data class Season(val number: String, val episodes: List<Item>)
/** Film detayı (sağlayıcının get_vod_info yanıtı) */
data class MovieInfo(
    val plot: String = "",
    val year: String = "",
    val duration: String = "",
    val genre: String = "",
    val rating: String = "",
    val director: String = "",
    val cast: String = "",
    val country: String = "",
    val originalName: String = "",
    val poster: String? = null,
    val backdrop: String? = null,
)
data class SeriesInfo(val plot: String, val meta: String, val cover: String?, val seasons: List<Season>)

/** Ekranlar arası paylaşılan oturum durumu */
object Session {
    var playlist: Playlist? = null
    var source: Source? = null
    var queue: List<Item> = emptyList()
    var queueIndex: Int = 0
    var seriesItem: Item? = null
    /** "LIVE:12" -> kategori adı (ebeveyn kontrolü için) */
    val catNames = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Sunucunun yetişkin olarak işaretlediği kategoriler ("LIVE:12") */
    val adultCats: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    fun sourceFor(p: Playlist): Source = if (p.type == "xtream") XtreamSource(p) else M3USource(p)

    /** Listeye bağlanır (bilgileri doğrular) ve oturumu ayarlar */
    suspend fun connect(store: Store, p: Playlist): Source {
        val src = sourceFor(p)
        if (src is XtreamSource) src.login() else src.items(Kind.LIVE)
        playlist = p; source = src
        catNames.clear(); adultCats.clear()
        ExtEpg.resetServerProbe()
        Players.resetFallback() // yeni listede tüm kanallar yine MPEG-TS ile başlar
        Parental.unlocked = false
        store.setLastPlaylist(p.id)
        return src
    }

    fun rememberCats(kind: Kind, cats: List<Category>) {
        for (c in cats) if (c.id != "*") {
            val k = Parental.catKey(kind, c.id)
            catNames[k] = c.name
            if (c.adult) adultCats += k
        }
    }
}

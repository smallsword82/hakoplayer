package com.hako.player

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * Kendini güncelleme: GitHub'daki version.json dosyaları okunur, daha yeni sürüm varsa sorulur,
 * APK indirilip Android'in paket yükleyicisiyle kurulur (kullanıcı ekranda onaylar).
 */
object Updater {
    /**
     * İki kaynak denetlenir: ayrı APK deposu (hakoplayer-release) ve ana depodaki update/ klasörü.
     * Hangisinde daha yeni sürüm varsa o kullanılır; biri erişilemezse (ör. gizli depo) diğeri yeterli.
     */
    private val SOURCES = listOf(
        "https://raw.githubusercontent.com/smallsword82/hakoplayer-release/main/",
        "https://raw.githubusercontent.com/smallsword82/hakoplayer/main/update/",
    )

    class Info(val code: Long, val name: String, val notes: String, val apks: List<String>)

    /** Uygulama açıkken otomatik denetim bir kez yapılır */
    private var autoChecked = false
    private var busy = false

    /**
     * Açılışta: önceki güncellemeden kalan kurulum dosyası ve yarım kalmış kurulum oturumları silinir
     * (eski sürümün kendisini Android güncelleme sırasında zaten kaldırır). Depolama şişmez.
     */
    fun cleanup(ctx: Context) {
        ctx.cacheDir.listFiles()?.filter { it.name.startsWith("update") && it.name.endsWith(".apk") }?.forEach { it.delete() }
        val pi = ctx.packageManager.packageInstaller
        pi.mySessions.forEach { s -> try { pi.abandonSession(s.sessionId) } catch (_: Exception) { } }
    }

    private fun currentCode(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    private fun fetchOne(base: String): Info? {
        val req = Request.Builder().url(base + "version.json?t=" + System.currentTimeMillis() / 60_000).build()
        return Net.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val j = JSONObject(r.body?.string() ?: return null)
            val apk = j.optString("apk", "HakoPlayer.apk")
            val code = j.getLong("versionCode")
            Info(code, j.getString("versionName"), j.optString("notes"),
                listOf((if (apk.startsWith("http")) apk else base + apk) + (if (apk.contains("?")) "&" else "?") + "v=" + code))
        }
    }

    /** Tüm kaynaklar paralel sorulur; en yeni sürüm seçilir, aynı sürümü sunan diğer kaynaklar yedek indirme adresi olur */
    private suspend fun fetch(): Info? = withContext(Dispatchers.IO) {
        val all = SOURCES.map { b -> async { try { fetchOne(b) } catch (_: Exception) { null } } }.awaitAll().filterNotNull()
        val best = all.maxByOrNull { it.code } ?: return@withContext null
        Info(best.code, best.name, best.notes, all.filter { it.code >= best.code }.flatMap { it.apks }.distinct())
    }

    /** manual = Ayarlar'dan basıldı: güncel olduğunu ya da hata olduğunu da söyler */
    fun check(act: AppCompatActivity, manual: Boolean) {
        if (!manual && (autoChecked || !Settings.autoUpdate)) return
        if (busy) return
        autoChecked = true
        act.lifecycleScope.launch {
            val info = try { fetch() } catch (_: Exception) { null }
            if (info == null) {
                if (manual) toast(act, "Güncelleme bilgisi alınamadı")
                else autoChecked = false // ağ yoksa sonraki açılışta yine dene
                return@launch
            }
            if (info.code <= currentCode(act)) {
                if (manual) toast(act, "HakoPlayer güncel (${info.name})")
                return@launch
            }
            // Ekran o an görünmüyorsa (ör. açılışta kanal tam ekran açıldı) sonra sorulur
            if (!act.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { autoChecked = false; return@launch }
            AlertDialog.Builder(act)
                .setTitle("Yeni sürüm: ${info.name}")
                .setMessage(info.notes.ifBlank { "HakoPlayer'ın yeni sürümü hazır." } + "\n\nŞimdi güncellensin mi?")
                .setPositiveButton("Güncelle") { _, _ -> download(act, info) }
                .setNegativeButton("Sonra", null)
                .show()
        }
    }

    private fun download(act: AppCompatActivity, info: Info) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            askInstallPermission(act); return
        }
        busy = true
        val tv = TextView(act).apply { setPadding(60, 40, 60, 20); textSize = 16f; text = "İndiriliyor…" }
        val dlg = AlertDialog.Builder(act).setTitle("HakoPlayer ${info.name}").setView(tv).setCancelable(false).show()
        act.lifecycleScope.launch {
            val file = File(act.cacheDir, "update.apk")
            var ok = false
            for (url in info.apks) {
            ok = try {
                withContext(Dispatchers.IO) {
                    Net.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                        if (!r.isSuccessful) return@withContext false
                        val body = r.body ?: return@withContext false
                        val total = body.contentLength()
                        var done = 0L; var lastPct = -1
                        body.byteStream().use { ins -> file.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                val pct = if (total > 0) (done * 100 / total).toInt() else -1
                                if (pct != lastPct) { lastPct = pct; withContext(Dispatchers.Main) { tv.text = "İndiriliyor… %$pct" } }
                            }
                        } }
                        total <= 0 || done == total
                    }
                }
            } catch (_: Exception) { false }
            if (ok) break // bu kaynak olmadıysa sıradakinden dene
            }
            if (!ok) { busy = false; dlg.dismiss(); toast(act, "İndirme başarısız, sonra tekrar deneyin"); return@launch }
            // CDN önbelleği eski APK'yı vermiş olabilir: sürümü kurmadan önce doğrula
            val got = withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                act.packageManager.getPackageArchiveInfo(file.path, 0)?.let {
                    if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
                }
            }
            if (got == null || got < info.code) {
                busy = false; dlg.dismiss(); file.delete()
                toast(act, "Eski dosya indi, birkaç dakika sonra tekrar deneyin"); return@launch
            }
            tv.text = "Kuruluyor…"
            try { installWithOpenButton(act, file) }
            catch (_: Exception) {
                // Klasik kurulum ekranı yoksa oturumlu kurulum (bittikten sonra uygulamayı elle açmak gerekir)
                try { withContext(Dispatchers.IO) { install(act, file) } }
                catch (e: Exception) { toast(act, "Kurulum başlatılamadı: ${e.message}") }
            }
            busy = false
            dlg.dismiss()
        }
    }

    /**
     * Android'in klasik kurulum ekranı: kurulum bitince "AÇ" düğmesi çıkar, yeni sürüm tek tuşla başlar.
     * (Android 10+ güncellenen uygulamanın kendini arka plandan yeniden başlatmasına izin vermiyor.)
     */
    @Suppress("DEPRECATION")
    private fun installWithOpenButton(act: AppCompatActivity, apk: File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(act, act.packageName + ".files", apk)
        AutoClose.hold = true
        act.startActivity(Intent(Intent.ACTION_INSTALL_PACKAGE).setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true))
    }

    /** Android'in paket yükleyicisine verir; onay ekranını [Receiver] açar */
    private fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("hako.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(ctx, id, Intent(ctx, Receiver::class.java), flags)
            s.commit(pending.intentSender)
        }
    }

    private fun askInstallPermission(act: AppCompatActivity) {
        AlertDialog.Builder(act).setTitle("İzin gerekli")
            .setMessage("Güncellemeyi kurabilmek için HakoPlayer'a \"bilinmeyen uygulamaları yükleme\" izni verin, sonra tekrar Güncelle'ye basın.\n\n" +
                "Fire TV: Ayarlar › Benim Fire TV'm › Geliştirici seçenekleri › Bilinmeyen uygulamaları yükle › HakoPlayer")
            .setPositiveButton("İzin ekranını aç") { _, _ ->
                try {
                    AutoClose.hold = true
                    act.startActivity(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
                } catch (_: Exception) { toast(act, "İzin ekranı açılamadı; ayarlardan elle verin") }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()

    /** Paket yükleyicinin sonucu: onay gerekiyorsa onay ekranı açılır */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    AutoClose.hold = true
                    ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> {}
                PackageInstaller.STATUS_FAILURE_ABORTED -> {}
                else -> Toast.makeText(ctx, "Güncelleme kurulamadı: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""}", Toast.LENGTH_LONG).show()
            }
        }
    }
}

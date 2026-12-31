package com.hako.player

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.abs

/**
 * Kullanım şekli: dokunmatik (telefon, tablet, araç) ya da kumanda (TV).
 * Yalnızca düzeni, düğme boyunu ve çıkış davranışını belirler; dokunma ve kumanda tuşları her iki
 * şekilde de çalışır, yanlış seçen ekranda takılıp kalmaz.
 */
object Ui {
    private var tvDevice = false

    fun init(ctx: Context) {
        val pm = ctx.packageManager
        tvDevice = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) || pm.hasSystemFeature("amazon.hardware.fire_tv")
    }

    fun isTv(mode: String, tvDevice: Boolean) = when (mode) { "tv" -> true; "touch" -> false; else -> tvDevice }

    val tv: Boolean get() = isTv(Settings.uiMode, tvDevice)
    val touch: Boolean get() = !tv
    val autoName: String get() = if (tvDevice) "kumanda" else "dokunmatik"

    /** Geri düğmesi (btn_back) olan her ekranda: dokunmatikte görünür ve sistemin Geri'siyle aynı işi yapar */
    fun installBack(app: Application) = app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: Activity) {
            // Oynatıcı tam ekrandır, orada yalnızca üst çubuk çentikten kaçar
            avoidBars(if (a is PlayerActivity) a.findViewById(R.id.overlay) else a.findViewById(android.R.id.content), a is PlayerActivity)
            val b = a.findViewById<View>(R.id.btnBack) ?: return
            b.visibility = if (touch) View.VISIBLE else View.GONE
            b.setOnClickListener { (a as ComponentActivity).onBackPressedDispatcher.onBackPressed() }
        }
        override fun onActivityCreated(a: Activity, s: Bundle?) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivityStopped(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
        override fun onActivityDestroyed(a: Activity) {}
    })

    /** Android 15+ içeriği durum/gezinme çubuğunun altına da çizer: üst satır (Geri) onların altında kalmasın */
    private fun avoidBars(v: View?, cutoutOnly: Boolean) {
        if (v == null || v.getTag(R.id.btnBack) != null) return
        v.setTag(R.id.btnBack, true)
        val l = v.paddingLeft; val t = v.paddingTop; val r = v.paddingRight; val b = v.paddingBottom
        val types = WindowInsetsCompat.Type.displayCutout() or if (cutoutOnly) 0 else WindowInsetsCompat.Type.systemBars()
        ViewCompat.setOnApplyWindowInsetsListener(v) { _, w ->
            val i = w.getInsets(types)
            v.setPadding(l + i.left, t + i.top, r + i.right, b + if (cutoutOnly) 0 else i.bottom)
            w
        }
        ViewCompat.requestApplyInsets(v)
    }

    /** Dokunmatik kullanımda satır/düğme parmakla rahat basılacak kadar yüksek olur */
    fun roomy(v: View, dp: Int = 48) {
        if (touch) v.minimumHeight = (dp * v.resources.displayMetrics.density).toInt()
    }
}

enum class Swipe {
    UP, DOWN, LEFT, RIGHT;

    companion object {
        /** Parmağın gittiği yön; kısa ya da çapraz hareket kaydırma sayılmaz (null) */
        fun of(dx: Float, dy: Float, min: Float): Swipe? = when {
            abs(dx) >= min && abs(dx) > abs(dy) * 1.5f -> if (dx > 0) RIGHT else LEFT
            abs(dy) >= min && abs(dy) > abs(dx) * 1.5f -> if (dy > 0) DOWN else UP
            else -> null
        }
    }
}

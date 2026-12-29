package com.hako.player

import android.content.Context
import android.content.pm.PackageManager
import android.view.View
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

package com.hako.player

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process

/**
 * Uygulamadan çıkılınca süreci tamamen kapatır (arka planda bellek/bağlantı tutmasın).
 * TV'de Ana ekran tuşu da çıkış sayılır; telefonda yalnızca "Çık" (uygulama değiştirince kapanmaz).
 */
object AutoClose {
    /** Kurulum/izin ekranı açılırken true: APK'yı sunan süreç kapanmasın. Uygulamaya dönünce sıfırlanır. */
    @Volatile var hold = false

    fun install(app: Application) {
        val pm = app.packageManager
        val tv = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) || pm.hasSystemFeature("amazon.hardware.fire_tv")
        val handler = Handler(Looper.getMainLooper())
        val close = Runnable {
            if (hold) return@Runnable
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            try { am.appTasks.forEach { it.finishAndRemoveTask() } } catch (_: Exception) { }
            // Ekranlar onDestroy'da oynatıcıyı bıraksın, sonra süreç biter
            handler.postDelayed({ Process.killProcess(Process.myPid()) }, 500)
        }
        var started = 0
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                hold = false
                handler.removeCallbacksAndMessages(null)
            }
            override fun onActivityStopped(a: Activity) {
                started--
                // Kısa bekleme: ekran yeniden oluşturuluyorsa iptal olur, ayarlar diske yazılır
                if (started == 0 && !a.isChangingConfigurations && (tv || a.isFinishing)) handler.postDelayed(close, 1000)
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}

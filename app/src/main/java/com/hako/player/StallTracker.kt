package com.hako.player

/**
 * Sık donan canlı kanallarda tamponu kendiliğinden büyütür: [WINDOW_MS] içinde [STALLS] donma olursa
 * o kanal için bir üst basamağa geçilir. Diğer kanallar ayardaki hızla açılmaya devam eder.
 * Uygulama kapanınca ya da liste değişince unutulur.
 */
class StallTracker {
    private val stalls = HashMap<String, ArrayList<Long>>()
    private val levels = HashMap<String, Int>()

    /** Kanal için gereken en az tampon (ms); 0 = ayardaki değer yeterli */
    @Synchronized fun bufferMs(key: String?): Int = levels[key] ?: 0

    /** Donma bildirir. baseMs: ayardan gelen yeniden başlama tamponu. Dönen: güncel en az tampon (ms) */
    @Synchronized fun onStall(key: String, now: Long, baseMs: Int): Int {
        val list = stalls.getOrPut(key) { ArrayList() }
        list.removeAll { now - it > WINDOW_MS }
        list += now
        if (list.size >= STALLS) {
            val current = maxOf(baseMs, bufferMs(key))
            STEPS_MS.firstOrNull { it > current }?.let { levels[key] = it }
            list.clear()
        }
        return bufferMs(key)
    }

    @Synchronized fun clear() { stalls.clear(); levels.clear() }

    companion object {
        const val STALLS = 2
        const val WINDOW_MS = 60_000L
        val STEPS_MS = listOf(3_000, 6_000, 12_000)
    }
}

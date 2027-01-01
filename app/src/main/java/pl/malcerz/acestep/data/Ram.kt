package pl.malcerz.acestep.data

import android.app.ActivityManager
import android.content.Context

/**
 * RAM całego telefonu. Bufory NPU nie wliczają się do pamięci procesu aplikacji,
 * więc wiarygodny jest tylko pomiar systemowy i jego zmiana od startu generowania.
 */
data class Ram(val usedBytes: Long, val totalBytes: Long) {
    companion object {
        fun read(context: Context): Ram {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            return Ram(info.totalMem - info.availMem, info.totalMem)
        }
    }
}

/** Zużycie od [startBytes] (początek generowania) do [peakBytes] (szczyt). */
data class RamPeak(val startBytes: Long, val peakBytes: Long, val totalBytes: Long) {
    val growthBytes get() = (peakBytes - startBytes).coerceAtLeast(0)
    fun with(now: Ram) = copy(peakBytes = maxOf(peakBytes, now.usedBytes))

    companion object {
        fun from(now: Ram) = RamPeak(now.usedBytes, now.usedBytes, now.totalBytes)
    }
}

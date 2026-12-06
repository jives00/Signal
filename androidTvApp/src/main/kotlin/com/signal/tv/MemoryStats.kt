package com.signal.tv

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File

/**
 * A one-line memory summary for the app log, cheap enough for any thread: the app's native and Java
 * heaps, how long the process has run, and what the device has left. Added (2026-12-06) to see whether
 * buffering that grows with watch time follows memory: the Downstairs Shield's process sat at 550 MB of
 * native heap after 21 hours, with the device's swap full. No PSS here: `Debug.getMemoryInfo` is slow.
 */
object MemoryStats {
    fun summary(context: Context): String = runCatching {
        val rt = Runtime.getRuntime()
        val native = Debug.getNativeHeapAllocatedSize()
        val java = rt.totalMemory() - rt.freeMemory()
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val swap = swap()
        buildString {
            append("app ${mb(native)} native, ${mb(java)} of ${mb(rt.maxMemory())} Java, up ${uptime()}")
            append("; device ${mb(info.availMem)} free of ${mb(info.totalMem)}")
            if (swap != null) append(", swap ${mb(swap.first)} free of ${mb(swap.second)}")
            if (info.lowMemory) append(", low")
        }
    }.getOrElse { "memory unknown" }

    /** Swap free and total, from /proc/meminfo; null if it can't be read or there's none. */
    private fun swap(): Pair<Long, Long>? = runCatching {
        val lines = File("/proc/meminfo").readLines()
        fun kb(name: String) = lines.first { it.startsWith("$name:") }.split(Regex("\\s+"))[1].toLong() * 1024
        val total = kb("SwapTotal")
        if (total == 0L) null else kb("SwapFree") to total
    }.getOrNull()

    private fun uptime(): String {
        val m = (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 60_000
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    private fun mb(bytes: Long) = "${bytes / (1024 * 1024)} MB"
}

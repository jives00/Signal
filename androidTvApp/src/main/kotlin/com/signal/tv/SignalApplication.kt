package com.signal.tv

import android.app.Application
import com.signal.app.AppController
import com.signal.data.Log

/** Holds the app's object graph for the life of the process, across activity recreation. */
class SignalApplication : Application() {
    lateinit var platform: AndroidPlatform
        private set
    val controller: AppController by lazy {
        AppController(platform, Log { level, message ->
            when (level) {
                "E" -> android.util.Log.e(TAG, message)
                "W" -> android.util.Log.w(TAG, message)
                else -> android.util.Log.i(TAG, message)
            }
        }).also { c ->
            platform.player.log = c.log::info
            appLog = c.log::warn
            infoLog = c.log::info
        }
    }

    /** The app log once the controller exists; the watchdog never creates it from its own thread. */
    @Volatile private var appLog: ((String) -> Unit)? = null
    @Volatile private var infoLog: ((String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        platform = AndroidPlatform(this)
        MainThreadWatchdog { message -> appLog?.invoke(message) ?: android.util.Log.w(TAG, message) }.start()
        logMemoryPeriodically()
        // Back as the assistant after a force stop, when allowed (voice/AssistantKeeper.kt).
        com.signal.tv.voice.AssistantKeeper.start(this)
    }

    /**
     * A `Memory:` line every [MEMORY_LOG_MS], so Send logs shows whether memory climbs over a long
     * evening of watching (MemoryStats). Only once the controller exists; never creates it from here.
     */
    private fun logMemoryPeriodically() {
        Thread({
            while (true) {
                Thread.sleep(MEMORY_LOG_MS)
                infoLog?.invoke("Memory: ${MemoryStats.summary(this)}")
            }
        }, "memory-log").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /** The system asking for memory back is a sign of pressure; hiding the UI is routine, so not that. */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_UI_HIDDEN) return
        val name = when (level) {
            TRIM_MEMORY_RUNNING_MODERATE -> "running moderate"
            TRIM_MEMORY_RUNNING_LOW -> "running low"
            TRIM_MEMORY_RUNNING_CRITICAL -> "running critical"
            TRIM_MEMORY_BACKGROUND -> "background"
            TRIM_MEMORY_MODERATE -> "moderate"
            TRIM_MEMORY_COMPLETE -> "complete"
            else -> "level $level"
        }
        appLog?.invoke("Memory: the system asked to trim ($name); ${MemoryStats.summary(this)}")
    }

    private companion object {
        const val TAG = "Signal"
        const val MEMORY_LOG_MS = 30 * 60_000L
    }
}

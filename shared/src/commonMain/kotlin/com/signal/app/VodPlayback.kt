package com.signal.app

import com.signal.nas.NowPlaying
import com.signal.nas.PlayKind
import com.signal.data.ItemKeys
import com.signal.data.Log
import com.signal.data.SourceRepository
import com.signal.data.VodDetailRepository
import com.signal.data.VodRepository
import com.signal.data.WatchRepository
import com.signal.model.CredentialMasking
import com.signal.model.Episode
import com.signal.model.SeriesDetail
import com.signal.model.StreamUrls
import com.signal.model.VodItem
import com.signal.player.PlayRequest
import com.signal.player.VideoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Movie and episode playback (PLAN §4.3.10): what's playing, the resume position saved every 10
 * seconds and on pause, Back and leaving the app, and the next episode for autoplay (PLAN §4.3.9).
 * Live TV stays in PlaybackController; the two share the one player.
 */
class VodPlayback(
    private val player: VideoPlayer,
    private val sources: SourceRepository,
    private val details: VodDetailRepository,
    private val watch: WatchRepository,
    private val scope: CoroutineScope,
    private val log: Log,
    /** Which login of a source to play from (PLAN §9.1 → Provider accounts); null plays every source from its own. */
    private val accounts: ProviderAccounts? = null,
    /** Keeps a recording's place on the NAS, which owns it (dvr.md). */
    private val saveRecording: suspend (String, Long) -> Unit = { _, _ -> },
) {
    /** A recording to play: it isn't in the catalog and has no item, and its place is kept on the NAS. */
    data class RecordingTarget(val id: String, val url: String, val headers: Map<String, String>)

    data class Now(
        /** Null for a recording. */
        val item: VodItem?,
        val key: String,
        val title: String,
        /** Episodes: "S2 E3 · Title". */
        val subtitle: String?,
        val episode: Episode? = null,
        val series: SeriesDetail? = null,
        val seriesKey: String? = null,
        val recording: RecordingTarget? = null,
    ) {
        val next: Episode? get() = episode?.let { e -> series?.after(e.season, e.episode) }
    }

    private val _current = MutableStateFlow<Now?>(null)
    val current: StateFlow<Now?> = _current.asStateFlow()
    private var saver: Job? = null

    /** Where a recording got to, for coming back from the background. */
    private var recordingResumeMs = 0L

    /** Autoplay's "Still watching?" counter (PLAN §4.3.9): episodes in a row with no key pressed. */
    var unattendedEpisodes = 0

    /** [asKey] overrides the item's own: Play from… plays another source's copy under the title's key, so resume carries. */
    suspend fun playMovie(item: VodItem, fromStart: Boolean = false, asKey: String? = null) {
        val detail = details.movie(item)
        val key = asKey ?: ItemKeys.movie(item, detail?.tmdbId ?: item.tmdbId)
        val start = if (fromStart) 0 else watch.current().positions[key]?.positionMs ?: 0
        if (fromStart) watch.clearPosition(key)
        val own = sources.byId(item.sourceId) ?: return
        val login = accounts?.pickLogin(own, backups = false) ?: own.logins.first()
        val source = own.withLogin(login)
        val url = StreamUrls.movie(source, item, detail?.containerExt)
        val title = VodRepository.displayName(item)
        start(Now(item, key, title, null), url, source.headers, start, NowPlaying(own.id, login.id, PlayKind.MOVIE, item.id, title))
    }

    suspend fun playEpisode(series: VodItem, detail: SeriesDetail, episode: Episode, fromStart: Boolean = false) {
        val seriesKey = ItemKeys.series(series, detail.tmdbId ?: series.tmdbId)
        val key = ItemKeys.episode(seriesKey, episode)
        val start = if (fromStart) 0 else watch.current().positions[key]?.positionMs ?: 0
        if (fromStart) watch.clearPosition(key)
        val own = sources.byId(series.sourceId) ?: return
        val login = accounts?.pickLogin(own, backups = false) ?: own.logins.first()
        val source = own.withLogin(login)
        val now = Now(series, key, VodRepository.displayName(series), "${episode.code} · ${episode.title}", episode, detail, seriesKey)
        start(now, StreamUrls.episode(source, episode), source.headers, start, NowPlaying(own.id, login.id, PlayKind.EPISODE, series.id, now.title, now.subtitle))
    }

    /** The recording played last, for the Recordings page to put focus back on. */
    var lastRecordingId: String? = null
        private set

    fun playRecording(id: String, title: String, channelName: String, url: String, headers: Map<String, String>, startMs: Long) {
        lastRecordingId = id
        start(Now(null, "recording:$id", title, channelName, recording = RecordingTarget(id, url, headers)), url, headers, startMs)
    }

    private fun start(now: Now, url: String, headers: Map<String, String>, startMs: Long, usage: NowPlaying? = null) {
        saveNow()
        _current.value = now
        log.info("Play ${now.title}${now.subtitle?.let { " $it" } ?: ""} (${CredentialMasking.forLog(url)})${if (startMs > 0) " from ${startMs / 1000}s" else ""}")
        player.play(PlayRequest(url = url, headers = headers, isLive = false, startPositionMs = startMs, label = now.subtitle ?: now.title, usage = usage))
        saver?.cancel()
        saver = scope.launch {
            while (isActive) {
                delay(SAVE_EVERY_MS)
                if (!player.state.value.paused) saveNow()
            }
        }
    }

    /** Saves the position of what's playing (PLAN §4.3.10). At 90% it's marked watched instead. */
    fun saveNow() {
        val now = _current.value ?: return
        val pos = player.position()
        if (pos.durationMs <= 0) return
        now.recording?.let { recording ->
            recordingResumeMs = pos.positionMs
            scope.launch { runCatching { saveRecording(recording.id, pos.positionMs) } }
            return
        }
        val item = now.item ?: return
        val p = WatchRepository.Position(
            key = now.key,
            kind = if (now.episode != null) "EPISODE" else "MOVIE",
            vodItemId = item.id,
            episodeId = now.episode?.id,
            seriesKey = now.seriesKey,
            season = now.episode?.season,
            episode = now.episode?.episode,
            title = now.subtitle?.let { "${now.title} · $it" } ?: now.title,
            positionMs = pos.positionMs,
            durationMs = pos.durationMs,
            updatedAt = 0,
        )
        scope.launch { watch.savePosition(p) }
    }

    fun setPaused(paused: Boolean) {
        player.setPaused(paused)
        if (paused) saveNow()
    }

    /** Back, the end of a movie, or leaving the app: save and stop. */
    fun stop() {
        saveNow()
        saver?.cancel()
        player.stop()
        _current.value = null
    }

    /** The app went to the background (PLAN §4.2): save, free the decoder, and keep what was playing. */
    fun release() {
        saveNow()
        saver?.cancel()
        player.release()
    }

    /** Back from the background: play on from the saved position. */
    suspend fun resume() {
        val now = _current.value ?: return
        now.recording?.let { start(now, it.url, it.headers, recordingResumeMs); return }
        val item = now.item ?: return
        val episode = now.episode
        if (episode != null && now.series != null) playEpisode(item, now.series, episode) else playMovie(item)
    }

    /** A finished video: marked watched (it played to the end, so past 90%). */
    fun finished() {
        val now = _current.value ?: return
        saver?.cancel()
        // The NAS works out watched from the position.
        if (now.recording != null) return saveNow()
        val item = now.item ?: return
        scope.launch {
            watch.markWatched(now.key, if (now.episode != null) "EPISODE" else "MOVIE", item.id, now.seriesKey, now.episode?.season, now.episode?.episode)
        }
    }

    companion object {
        const val SAVE_EVERY_MS = 10_000L
    }
}

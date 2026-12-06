package com.signal.nas

import com.signal.data.Log
import com.signal.data.Settings
import com.signal.platform.AppInfo
import com.signal.platform.SecretBox
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.plugins.timeout
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readLine
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/**
 * The app's link to the NAS companion (PLAN §5.7): which of its two addresses answers, pairing, and
 * the device's key. The app works without it; everything here fails fast and quietly.
 */
class NasConnection(
    private val settings: Settings,
    private val http: HttpClient,
    private val secretBox: SecretBox,
    private val appInfo: AppInfo,
    private val log: Log,
    private val pollMs: Long = POLL_MS,
) : com.signal.sync.SyncTransport {
    enum class Via(val label: String) { HOME("home network"), TAILSCALE("Tailscale") }

    sealed interface Status {
        data object NotPaired : Status
        data object Checking : Status
        data class Connected(val deviceName: String, val via: Via, val address: String) : Status
        /** Paired, but neither address answers: the app carries on standalone. */
        data object Unreachable : Status
        /** The web admin forgot this device; it has to pair again. */
        data object Removed : Status
    }

    sealed interface Pairing {
        data object Searching : Pairing
        data class ShowCode(val code: String, val via: Via, val address: String) : Pairing
        data class Paired(val deviceName: String) : Pairing
        data class Failed(val message: String) : Pairing
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val _status = MutableStateFlow(if (isPaired) Status.Checking else Status.NotPaired)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The address that answered last, tried first next time. */
    private var active: Pair<Via, String>? = null

    val homeAddress: String get() = settings.raw(Settings.Key.NAS_HOME_ADDRESS) ?: DEFAULT_HOME
    val tailscaleAddress: String get() = settings.raw(Settings.Key.NAS_TAILSCALE_ADDRESS) ?: DEFAULT_TAILSCALE

    fun setAddresses(home: String, tailscale: String) {
        settings.put(Settings.Key.NAS_HOME_ADDRESS, home.trim().takeIf { it.isNotEmpty() && it != DEFAULT_HOME })
        settings.put(Settings.Key.NAS_TAILSCALE_ADDRESS, tailscale.trim().takeIf { it.isNotEmpty() && it != DEFAULT_TAILSCALE })
        active = null
    }

    val isPaired: Boolean get() = settings.raw(Settings.Key.NAS_API_KEY) != null

    private val apiKey: String? get() = settings.raw(Settings.Key.NAS_API_KEY)?.let { runCatching { secretBox.decrypt(it) }.getOrNull() }

    private fun addresses(): List<Pair<Via, String>> =
        listOf(Via.HOME to homeAddress, Via.TAILSCALE to tailscaleAddress).filter { it.second.isNotBlank() }.map { it.first to baseUrl(it.second) }

    /**
     * Asks /health on both addresses at once and keeps the first that answers (PLAN §5.7). A
     * companion whose database is down still answers, so it still counts as found.
     */
    suspend fun findAddress(): Pair<Via, String>? {
        val found = channelFlow {
            for (candidate in addresses()) launch {
                val answered = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    runCatching { json.decodeFromString<NasHealth>(http.get(candidate.second + NasPaths.HEALTH).bodyAsText()) }.isSuccess
                } == true
                if (answered) send(candidate)
            }
        }.firstOrNull()
        active = found
        return found
    }

    /**
     * One request to the companion: the address that worked last, and on a failure the search again
     * and one retry (PLAN §5.7: "it re-checks inside the request path"). Null when the NAS is unreachable.
     */
    private suspend fun call(timeoutMs: Long = REQUEST_TIMEOUT_MS, block: suspend (base: String) -> HttpResponse): HttpResponse? {
        repeat(2) { attempt ->
            val target = (if (attempt == 0) active else null) ?: findAddress() ?: return null
            try {
                return withTimeout(timeoutMs) { block(target.second) }
            } catch (e: CancellationException) {
                // withTimeout's own cancellation is a failed attempt; the caller's is not.
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            } catch (_: Exception) {
            }
            active = null
        }
        return null
    }

    private fun HttpRequestBuilder.asDevice() {
        apiKey?.let { header(DEVICE_KEY_HEADER, bearer(it)) }
        header(APP_VERSION_HEADER, appInfo.versionName)
    }

    /** On launch and on returning to the foreground: is the key still good, and which address? */
    suspend fun check() {
        if (!isPaired) { _status.value = Status.NotPaired; return }
        if (_status.value !is Status.Connected) _status.value = Status.Checking
        val response = call { base -> http.get(base + NasPaths.ME) { asDevice() } }
        val before = _status.value
        _status.value = when {
            response == null -> Status.Unreachable
            response.status == HttpStatusCode.Unauthorized -> {
                log.warn("NAS: this device was removed in the web admin")
                settings.put(Settings.Key.NAS_API_KEY, null)
                Status.Removed
            }
            response.status.isSuccess() -> runCatching { json.decodeFromString<DeviceInfo>(response.bodyAsText()) }.getOrNull()?.let { me ->
                settings.put(Settings.Key.NAS_DEVICE_NAME, me.name)
                val (via, address) = active ?: (Via.HOME to "")
                Status.Connected(me.name, via, address)
            } ?: Status.Unreachable
            // Answering, but not ready (the database is still connecting): keep the key, try later.
            else -> Status.Unreachable
        }
        // Only changes, so a NAS that's out of reach for days shows up in Send logs once each way.
        val after = _status.value
        if (after is Status.Unreachable && before !is Status.Unreachable) {
            log.warn("NAS: unreachable at the home address and over Tailscale" + (response?.let { " (answered ${it.status.value})" } ?: ""))
        } else if (after is Status.Connected && (before !is Status.Connected || before.via != after.via)) {
            log.info("NAS: connected over ${after.via.label}")
        }
    }

    /**
     * Pairing (PLAN §5.7): shows a 6-digit code until someone approves it in the web admin, then
     * keeps the key. An expired code is replaced by a new one. It runs until the collector stops, for
     * example when the screen showing the code closes.
     */
    fun pair(): Flow<Pairing> = flow {
        emit(Pairing.Searching)
        while (true) {
            val response = call { base ->
                http.post(base + NasPaths.PAIR) {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(PairRequest.serializer(), PairRequest(settings.deviceId, appInfo.deviceModel, appInfo.deviceModel, appInfo.versionName)))
                }
            }
            if (response == null) {
                emit(Pairing.Failed("Couldn't reach the NAS at $homeAddress or $tailscaleAddress."))
                return@flow
            }
            if (!response.status.isSuccess()) {
                emit(Pairing.Failed(response.bodyAsText().take(200).ifBlank { "The NAS refused: ${response.status}" }))
                return@flow
            }
            val started = json.decodeFromString<PairStarted>(response.bodyAsText())
            emit(Pairing.ShowCode(started.code, active?.first ?: Via.HOME, active?.second.orEmpty()))
            log.info("NAS: pairing, code shown")
            while (true) {
                delay(pollMs)
                // A failed poll (Wi-Fi blip) just waits for the next one.
                val polled = call { base -> http.get(base + NasPaths.pairStatus(started.pairingId)) } ?: continue
                val status = runCatching { json.decodeFromString<PairStatus>(polled.bodyAsText()) }.getOrNull() ?: continue
                when (status.state) {
                    PairState.PENDING -> Unit
                    PairState.EXPIRED -> break
                    PairState.APPROVED -> {
                        val key = status.apiKey ?: break
                        settings.put(Settings.Key.NAS_API_KEY, secretBox.encrypt(key))
                        val name = status.deviceName ?: appInfo.deviceModel
                        settings.put(Settings.Key.NAS_DEVICE_NAME, name)
                        log.info("NAS: paired as $name")
                        val (via, address) = active ?: (Via.HOME to "")
                        _status.value = Status.Connected(name, via, address)
                        emit(Pairing.Paired(name))
                        return@flow
                    }
                }
            }
        }
    }

    // ---- Guide (PLAN §6: the NAS build first, the device's own build as the fallback) ----------

    /** The NAS's latest guide build, or null when there's none, or no NAS to ask. */
    suspend fun guideMeta(): NasGuideMeta? {
        if (!isPaired) return null
        val response = call { base -> http.get(base + NasGuidePaths.META) { asDevice() } } ?: return null
        if (!response.status.isSuccess()) return null
        return runCatching { json.decodeFromString<NasGuideMeta>(response.bodyAsText()) }.getOrNull()
    }

    /** Downloads the build [meta] describes into [outPath], unpacked and checked. False on any failure. */
    suspend fun downloadGuide(meta: NasGuideMeta, outPath: String): Boolean {
        val key = apiKey ?: return false
        val headers = mapOf(DEVICE_KEY_HEADER to bearer(key), APP_VERSION_HEADER to appInfo.versionName)
        repeat(2) {
            val base = active?.second ?: findAddress()?.second ?: return false
            val ok = runCatching {
                withTimeout(DOWNLOAD_TIMEOUT_MS) {
                    // Blocking file I/O, so off the caller's thread.
                    withContext(kotlinx.coroutines.Dispatchers.IO) { com.signal.guide.downloadGunzipped(http, base + NasGuidePaths.FILE, headers, outPath, meta.sha256) }
                }
            }.onFailure { if (it is CancellationException && it !is kotlinx.coroutines.TimeoutCancellationException) throw it }
                .onFailure { log.warn("NAS guide download failed: ${it.message}") }.isSuccess
            if (ok) return true
            active = null
        }
        return false
    }

    // ---- VOD enrichment (PLAN §4.3.12) ----------------------------------------------------------

    sealed interface IndexResult {
        data class Fresh(val index: VodIndex) : IndexResult
        data object Unchanged : IndexResult
        data object Failed : IndexResult
    }

    /** The companion's VOD index, unless it's still version [have]. */
    suspend fun vodIndex(have: Long?): IndexResult {
        if (!isPaired) return IndexResult.Failed
        val response = call(SYNC_TIMEOUT_MS) { base ->
            http.get(base + NasVodPaths.INDEX) {
                asDevice()
                have?.let { url.parameters.append("have", it.toString()) }
            }
        } ?: return IndexResult.Failed
        return when {
            response.status == HttpStatusCode.NotModified -> IndexResult.Unchanged
            response.status.isSuccess() -> runCatching { IndexResult.Fresh(json.decodeFromString<VodIndex>(response.bodyAsText())) }.getOrDefault(IndexResult.Failed)
            else -> IndexResult.Failed
        }
    }

    sealed interface IndexPageResult {
        data class Fresh(val page: VodIndexPage) : IndexPageResult
        data object Unchanged : IndexPageResult
        /** The index changed between pages: start again later. */
        data object Changed : IndexPageResult
        /** A companion from before paging: use [vodIndex]. */
        data object NotSupported : IndexPageResult
        data object Failed : IndexPageResult
    }

    /** Page [page] of the VOD index: page 0 unless it's still version [have], the rest of [version] only. */
    suspend fun vodIndexPage(page: Int, have: Long? = null, version: Long? = null): IndexPageResult {
        if (!isPaired) return IndexPageResult.Failed
        val response = call(SYNC_TIMEOUT_MS) { base ->
            http.get(base + NasVodPaths.INDEX_PAGE) {
                asDevice()
                url.parameters.append("page", page.toString())
                have?.let { url.parameters.append("have", it.toString()) }
                version?.let { url.parameters.append("version", it.toString()) }
            }
        } ?: return IndexPageResult.Failed
        return when {
            response.status == HttpStatusCode.NotModified -> IndexPageResult.Unchanged
            response.status == HttpStatusCode.Conflict -> IndexPageResult.Changed
            response.status == HttpStatusCode.NotFound && page == 0 -> IndexPageResult.NotSupported
            response.status.isSuccess() -> {
                val body = response.bodyAsText()
                // Up to about 1 MB: parsed off the UI thread.
                withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { IndexPageResult.Fresh(json.decodeFromString<VodIndexPage>(body)) } }
                    .getOrDefault(IndexPageResult.Failed)
            }
            else -> IndexPageResult.Failed
        }
    }

    /** One title's enriched metadata; null when it isn't matched or the NAS is out of reach. */
    suspend fun vodMeta(itemId: String): VodMeta? {
        if (!isPaired) return null
        val response = call { base -> http.get(base + NasVodPaths.meta(itemId)) { asDevice() } } ?: return null
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        // Off the UI thread: the series page asks from its composition (PLAN §8 → milestone 5).
        return withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { json.decodeFromString<VodMeta>(body) }.getOrNull() }
    }

    /** The profile's recordings (dvr.md). Null when the companion can't be reached, which isn't the same as having none. */
    suspend fun recordings(): NasRecordings? {
        if (!isPaired) return null
        val response = call { base -> http.get(base + NasRecordingPaths.LIST) { asDevice() } } ?: return null
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        return withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { json.decodeFromString<NasRecordings>(body) }.getOrNull() }
    }

    /**
     * ESPN's games for the week, from the companion's copy (live-sports.md → Round 2). Null when it isn't
     * paired, can't be reached or is older than the route: the TV then asks ESPN itself.
     */
    suspend fun sportsGames(): List<com.signal.sports.EspnGame>? {
        if (!isPaired) return null
        val response = call(SPORTS_TIMEOUT_MS) { base -> http.get(base + com.signal.sports.EspnPaths.GAMES) { asDevice() } } ?: return null
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        return withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { json.decodeFromString<com.signal.sports.EspnGames>(body).games }.getOrNull() }
    }

    /** The companion's games around now, for their status and score; null as for [sportsGames], or from a companion before 1.1.16. */
    suspend fun sportsGamesNow(): List<com.signal.sports.EspnGame>? {
        if (!isPaired) return null
        val response = call(SPORTS_TIMEOUT_MS) { base -> http.get(base + com.signal.sports.EspnPaths.NOW) { asDevice() } } ?: return null
        if (!response.status.isSuccess()) return null
        val body = response.bodyAsText()
        return runCatching { json.decodeFromString<com.signal.sports.EspnGames>(body).games }.getOrNull()
    }

    /** Where to play a recording from, and the device key to send: a header, never in the URL. Null when no address has answered. */
    fun recordingPlayback(id: String): Pair<String, Map<String, String>>? {
        val base = active?.second ?: return null
        val key = apiKey ?: return null
        return (base + NasRecordingPaths.playlist(id)) to mapOf(DEVICE_KEY_HEADER to bearer(key))
    }

    /** Sets a recording. The answer says why not: a TV away from home must be told, never left thinking it's set (dvr.md). */
    suspend fun scheduleRecording(streamId: String, start: Long, stop: Long, title: String, details: RecordingDetails? = null): RecordingAnswer {
        val response = if (!isPaired) null else call(RECORD_TIMEOUT_MS) { base ->
            http.post(base + NasRecordingPaths.LIST) {
                asDevice()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(NasRecordingRequest(streamId, start, stop, title, details)))
            }
        }
        response ?: return if (canReach()) RecordingAnswer.NoAnswer else RecordingAnswer.OutOfReach
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) return RecordingAnswer.Refused(body)
        val set = runCatching { json.decodeFromString<NasRecordingSet>(body) }.getOrNull() ?: return RecordingAnswer.OutOfReach
        return RecordingAnswer.Set(set.conflict)
    }

    /** Whether the companion is there at all: what tells "away from home" from "it didn't answer". */
    suspend fun canReach(): Boolean = findAddress() != null

    suspend fun stopRecording(id: String): Boolean =
        isPaired && call { base -> http.post(base + NasRecordingPaths.stop(id)) { asDevice() } }?.status?.isSuccess() == true

    suspend fun extendRecording(id: String, minutes: Int): Boolean =
        isPaired && call { base ->
            http.post(base + NasRecordingPaths.extend(id)) {
                asDevice()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(NasRecordingExtend(minutes)))
            }
        }?.status?.isSuccess() == true

    suspend fun saveRecordingPosition(id: String, positionMs: Long): Boolean {
        if (!isPaired) return false
        return call { base ->
            http.post(base + NasRecordingPaths.progress(id)) {
                asDevice()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(NasRecordingProgress(positionMs)))
            }
        }?.status?.isSuccess() == true
    }

    suspend fun keepRecording(id: String): Boolean =
        isPaired && call { base -> http.post(base + NasRecordingPaths.keep(id)) { asDevice() } }?.status?.isSuccess() == true

    suspend fun deleteRecording(id: String): Boolean =
        isPaired && call { base -> http.delete(base + NasRecordingPaths.one(id)) { asDevice() } }?.status?.isSuccess() == true

    /** Settings → About → Send logs (PLAN §4.3.15): the app's own masked log lines. False when it didn't arrive. */
    suspend fun sendLogs(text: String): Boolean {
        if (!isPaired) return false
        val response = call(SYNC_TIMEOUT_MS) { base ->
            http.post(base + NasPaths.LOGS) {
                asDevice()
                contentType(ContentType.Text.Plain)
                setBody(text)
            }
        } ?: return false
        return response.status.isSuccess()
    }

    /**
     * Backup logins (PLAN §9.1): whether anything else plays through [accountId]'s account of [sourceId]
     * now, by the companion's count. Null when it can't say (unpaired, out of reach, or an older
     * companion), which a caller treats as in use.
     */
    suspend fun loginInUse(sourceId: String, accountId: String): Boolean? {
        if (!isPaired) return null
        val response = call { base ->
            http.get(base + NasPaths.LOGIN_IN_USE) {
                asDevice()
                url.parameters.append("source", sourceId)
                url.parameters.append("account", accountId)
            }
        } ?: return null
        if (!response.status.isSuccess()) return null
        return runCatching { json.decodeFromString<LoginUse>(response.bodyAsText()).inUse }.getOrNull()
    }

    /** What this device plays from a source, for the dashboard. True when the companion took it. */
    suspend fun reportPlaying(playing: NowPlaying): Boolean {
        if (!isPaired) return false
        val response = call { base ->
            http.post(base + NasPaths.PLAYING) {
                asDevice()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(NowPlaying.serializer(), playing))
            }
        } ?: return false
        return response.status.isSuccess()
    }

    /** Where images come from right now: the companion that answered last, or null to use TMDB's CDN. */
    fun imageUrl(size: String, path: String): String {
        val base = active?.second?.takeIf { isPaired && _status.value is Status.Connected }
        return if (base != null) "$base${NasVodPaths.IMAGES}/$size$path" else TmdbImages.direct(size, path)
    }

    /** A title's provider poster through the companion's cache (PLAN §4.3.12), or null when it's out of reach. */
    fun providerImageUrl(itemId: String): String? {
        val base = active?.second?.takeIf { isPaired && _status.value is Status.Connected } ?: return null
        return base + NasVodPaths.providerImage(itemId)
    }

    // ---- Settings sync (PLAN §5.5, §9.2) --------------------------------------------------------

    override suspend fun push(request: com.signal.sync.PushRequest): com.signal.sync.PushResult? {
        if (!isPaired) return null
        val response = call(SYNC_TIMEOUT_MS) { base ->
            http.post(base + com.signal.sync.SyncPaths.PUSH) {
                asDevice()
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(com.signal.sync.PushRequest.serializer(), request))
            }
        } ?: return null
        return response.decodeOrReport(com.signal.sync.PushResult.serializer())
    }

    override suspend fun pull(since: Long): com.signal.sync.PullResult? {
        if (!isPaired) return null
        val response = call(SYNC_TIMEOUT_MS) { base ->
            http.get(base + com.signal.sync.SyncPaths.PULL) {
                asDevice()
                url.parameters.append("since", since.toString())
                url.parameters.append("schema", com.signal.sync.BUNDLE_SCHEMA.toString())
            }
        } ?: return null
        return response.decodeOrReport(com.signal.sync.PullResult.serializer())
    }

    private suspend fun <T> HttpResponse.decodeOrReport(serializer: kotlinx.serialization.KSerializer<T>): T? {
        if (status == HttpStatusCode.Unauthorized) { check(); return null }
        if (!status.isSuccess()) {
            // Refused (an incompatible version, no secret key on the NAS): say why in Settings.
            error(bodyAsText().take(200).ifBlank { "The NAS refused: $status" })
        }
        // Off the main thread: a pull carrying a few thousand items took 3.3 s to decode on the
        // Chromecast, mid-tune (1.2.0, Parents Living Room).
        val text = bodyAsText()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { json.decodeFromString(serializer, text) }
    }

    /**
     * The NAS's event stream (PLAN §9.2 → Real-time updates): emits each event until the connection
     * drops, then completes. The caller reconnects. The NAS sends a comment every 20 seconds, so a dead
     * connection is noticed within the socket timeout.
     */
    fun events(): Flow<com.signal.sync.SyncEvent> = flow {
        val key = apiKey ?: return@flow
        val base = active?.second ?: findAddress()?.second ?: return@flow
        http.prepareGet(base + com.signal.sync.SyncPaths.EVENTS) {
            header(DEVICE_KEY_HEADER, bearer(key))
            header(APP_VERSION_HEADER, appInfo.versionName)
            header("Accept", "text/event-stream")
            timeout {
                requestTimeoutMillis = io.ktor.client.plugins.HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                socketTimeoutMillis = EVENTS_SOCKET_TIMEOUT_MS
            }
        }.execute { response ->
            if (response.status == HttpStatusCode.Unauthorized) { check(); return@execute }
            if (!response.status.isSuccess()) return@execute
            val channel = response.bodyAsChannel()
            while (true) {
                val line = channel.readLine() ?: break
                if (!line.startsWith("data:")) continue
                runCatching { json.decodeFromString<com.signal.sync.SyncEvent>(line.removePrefix("data:").trim()) }.getOrNull()?.let { emit(it) }
            }
        }
    }

    /** Forgets the key on this device only. The web admin still lists it until forgotten there too. */
    fun unpair() {
        settings.put(Settings.Key.NAS_API_KEY, null)
        settings.put(Settings.Key.NAS_DEVICE_NAME, null)
        _status.value = Status.NotPaired
    }

    companion object {
        /** PLAN §5.7: the NAS's reserved LAN address, and its Tailscale name. */
        const val DEFAULT_HOME = "192.168.0.105:3013"
        const val DEFAULT_TAILSCALE = "synology:3013"
        const val PROBE_TIMEOUT_MS = 3_000L
        const val REQUEST_TIMEOUT_MS = 10_000L
        /** The companion may be fetching ESPN's week when asked. */
        const val SPORTS_TIMEOUT_MS = 20_000L
        /** Setting a recording can wait: giving up early leaves the user pressing again. */
        const val RECORD_TIMEOUT_MS = 30_000L
        const val POLL_MS = 2_000L
        const val DOWNLOAD_TIMEOUT_MS = 10 * 60_000L
        const val SYNC_TIMEOUT_MS = 30_000L
        const val EVENTS_SOCKET_TIMEOUT_MS = 60_000L

        /** "192.168.0.105:3013" → "http://192.168.0.105:3013"; a scheme the user typed is kept. */
        fun baseUrl(address: String): String {
            val a = address.trim().trimEnd('/')
            return if ("://" in a) a else "http://$a"
        }
    }
}

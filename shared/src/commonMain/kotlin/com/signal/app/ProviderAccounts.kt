package com.signal.app

import com.signal.data.Log
import com.signal.data.Settings
import com.signal.model.Source
import com.signal.model.SourceAccount
import com.signal.parse.XtreamParser
import com.signal.player.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock

/**
 * Provider accounts (PLAN §9.1 → Provider accounts): which login of a source a play goes through.
 *
 * A device plays from the login it's given (the device setting source_accounts), unless the provider
 * says that login's streams are all in use when playback starts: then it borrows a login with a free
 * one, so it doesn't cut off another TV that shares the login. Changing channels keeps the login in
 * use without asking, because this device's own stream is what makes it look busy, and providers keep
 * counting a stopped stream for a while. When every login is busy it plays from its own anyway.
 */
class ProviderAccounts(
    private val settings: Settings,
    private val log: Log,
    playerState: StateFlow<PlaybackState>,
    scope: CoroutineScope,
    /** The provider's answer for one login; null when it doesn't answer in time. */
    private val check: suspend (Source) -> XtreamParser.AccountInfo?,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** The companion's word on whether anything else plays through a login's account; null when it can't say. */
    private val inUse: suspend (Source, SourceAccount) -> Boolean? = { _, _ -> null },
) {
    /** The source and login this device last played from. */
    private var held: Pair<String, String>? = null
    /** When this device last picked a login or stopped playing; while it plays, [playing] is true. */
    private var usedAt = 0L
    private var playing = false

    init {
        scope.launch {
            playerState.map { it.status }.distinctUntilChanged().collect { status ->
                val was = playing
                playing = status == PlaybackState.Status.BUFFERING || status == PlaybackState.Status.PLAYING
                if (was && !playing) usedAt = now()
            }
        }
    }

    /** The login [source] plays from on this device when it's free. */
    fun chosen(source: Source): SourceAccount {
        val id = chosenIds()[source.id]
        return source.logins.firstOrNull { it.id == id } ?: source.logins.first()
    }

    /** Settings → Sources → (source) → Account: this device's login for [sourceId]; [SourceAccount.MAIN] clears it. */
    fun choose(sourceId: String, accountId: String) {
        val ids = chosenIds().toMutableMap()
        if (accountId == SourceAccount.MAIN) ids.remove(sourceId) else ids[sourceId] = accountId
        settings.put(Settings.Key.SOURCE_ACCOUNTS, if (ids.isEmpty()) null else JsonObject(ids.mapValues { JsonPrimitive(it.value) }).toString())
        if (held?.first == sourceId) held = null
    }

    private fun chosenIds(): Map<String, String> = parseChosen(settings.raw(Settings.Key.SOURCE_ACCOUNTS))

    /** [source] with the login to play from now. A source with one login comes back as it is. */
    suspend fun pick(source: Source): Source = source.withLogin(pickLogin(source))

    /**
     * The login to play [source] from now. [backups] false keeps backup logins out: on-demand play can't
     * give one back when its owner starts, so only live TV borrows them.
     */
    suspend fun pickLogin(source: Source, backups: Boolean = true): SourceAccount {
        val logins = source.logins
        if (logins.size < 2) return logins.first()
        held?.takeIf { it.first == source.id && stillHeld() }?.let { (_, id) -> logins.firstOrNull { it.id == id } }
            // A held backup login is kept only while its owner still isn't on it.
            ?.takeIf { !it.backup || (backups && inUse(source, it) == false) }?.let { return it }
        val home = chosen(source)
        val homeInfo = check(source.withLogin(home))
        val use = when (isFree(homeInfo)) {
            false -> {
                val others = ask(source, logins.filter { it.id != home.id && !it.backup })
                val found = others.firstOrNull { isFree(it.second) == true }?.first
                    ?: if (backups) lendable(source, logins.filter { it.id != home.id && it.backup }) else null
                val counts = describe(listOf(home to homeInfo) + others)
                if (found == null) log.info("Account: every login of ${source.name} is in use ($counts); playing from ${home.name}")
                else log.info("Account: ${home.name} is in use; borrowing ${found.name}${if (found.backup) " (backup)" else ""} ($counts)")
                found ?: home
            }
            // Logged so a later "provider ended the stream" can be traced to what the provider said here.
            else -> home.also { log.info("Account: playing from ${home.name} (${describe(listOf(home to homeInfo))})") }
        }
        held = source.id to use.id
        usedAt = now()
        return use
    }

    /**
     * The provider ended the stream playing through [current] after it had played: usually another player
     * joined the same login. A login with a free stream to move to, or null to stay on [current] (the
     * player reconnects there by itself, and buffering beats stopping). Every login is asked, and logged.
     * A backup login is never stayed on: see [reclaimed].
     */
    suspend fun afterDrop(source: Source, current: SourceAccount): SourceAccount? {
        if (source.logins.size < 2) return null
        val answers = ask(source, source.logins.filter { !it.backup })
        val counts = describe(answers)
        val found = answers.firstOrNull { it.first.id != current.id && isFree(it.second) == true }?.first
            ?: lendable(source, source.logins.filter { it.id != current.id && it.backup })
        if (found == null) {
            log.info("Account: the provider ended the stream on ${current.name}; no other login is free ($counts), staying")
            return null
        }
        log.info("Account: the provider ended the stream on ${current.name}; moving to ${found.name} ($counts)")
        held = source.id to found.id
        usedAt = now()
        return found
    }

    /**
     * Backup logins (PLAN §9.1): [current], a backup login, was taken back by its owner, either by the
     * companion's word or by the provider ending its stream. Another of the source's own logins with a
     * free stream, or null to stop: staying would cut the owner off, and they'd cut each other off.
     * Other backup logins aren't tried: whoever owns them is as likely to start.
     */
    suspend fun reclaimed(source: Source, current: SourceAccount): SourceAccount? {
        val answers = ask(source, source.logins.filter { !it.backup && it.id != current.id })
        val counts = describe(answers)
        val found = answers.firstOrNull { isFree(it.second) == true }?.first
        if (found == null) {
            log.info("Account: ${current.name} is in use by its own profile; no other login is free ($counts), stopping")
            if (held == source.id to current.id) held = null
            return null
        }
        log.info("Account: ${current.name} is in use by its own profile; moving to ${found.name} ($counts)")
        held = source.id to found.id
        usedAt = now()
        return found
    }

    /** Backup logins: whether the companion sees anything else on [login]'s account; null when it can't say. */
    suspend fun ownerOn(source: Source, login: SourceAccount): Boolean? = inUse(source, login)

    /** Each of [logins] with the provider's answer for it, asked all at once. */
    private suspend fun ask(source: Source, logins: List<SourceAccount>): List<Pair<SourceAccount, XtreamParser.AccountInfo?>> = coroutineScope {
        logins.map { async { it to check(source.withLogin(it)) } }.awaitAll()
    }

    /**
     * Failover (PLAN §4.5): the provider refused [source] with its connection limit. Another login not in
     * [tried] that has a free stream, or null. The source's own logins first, then a backup one.
     */
    suspend fun another(source: Source, tried: Set<String>): SourceAccount? {
        val left = source.logins.filter { it.id !in tried }
        val use = borrow(source, left.filter { !it.backup }) ?: lendable(source, left.filter { it.backup }) ?: return null
        held = source.id to use.id
        usedAt = now()
        return use
    }

    /**
     * The first of [backups] free to borrow: the provider says it has a free stream *and* the companion
     * sees nothing on its account. The provider's count has said 0 while its owner played on it
     * (2026-12-06), so its word alone isn't enough; without the companion's, a backup isn't used.
     */
    private suspend fun lendable(source: Source, backups: List<SourceAccount>): SourceAccount? {
        for (b in backups) {
            if (inUse(source, b) != false) continue
            if (free(source, b) == true) return b
        }
        return null
    }

    private fun stillHeld() = playing || now() - usedAt < HOLD_MS

    /** The first of [logins] the provider says has a free stream, asked all at once. */
    private suspend fun borrow(source: Source, logins: List<SourceAccount>): SourceAccount? = coroutineScope {
        logins.map { async { it to free(source, it) } }.awaitAll().firstOrNull { it.second == true }?.first
    }

    private suspend fun free(source: Source, login: SourceAccount): Boolean? = isFree(check(source.withLogin(login)))

    companion object {
        /** How long after a stop this device still counts a login as its own. */
        const val HOLD_MS = 60_000L

        /** The device setting source_accounts: source ID → account ID. */
        fun parseChosen(raw: String?): Map<String, String> = runCatching {
            Json.parseToJsonElement(raw ?: return emptyMap()).jsonObject
                .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
        }.getOrDefault(emptyMap())

        /** For the log: "Parents 1/1, Parents 2 0/1", with "no answer" or "not signed in" where it couldn't say. */
        fun describe(answers: List<Pair<SourceAccount, XtreamParser.AccountInfo?>>): String = answers.joinToString { (login, info) ->
            val counts = when {
                info == null -> "no answer"
                !info.authenticated -> "not signed in"
                else -> "${info.activeConnections ?: "?"}/${info.maxConnections ?: "?"}"
            }
            "${login.name} $counts"
        }

        /** True or false when the provider says; null when it can't tell (no answer, no counts). */
        fun isFree(info: XtreamParser.AccountInfo?): Boolean? {
            info ?: return null
            if (!info.authenticated) return false
            val max = info.maxConnections?.takeIf { it > 0 } ?: return null
            val active = info.activeConnections ?: return null
            return active < max
        }
    }
}

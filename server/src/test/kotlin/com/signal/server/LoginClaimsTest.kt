package com.signal.server

import com.signal.model.Source
import com.signal.model.SourceAccount
import com.signal.model.SourceKind
import com.signal.nas.LoginUse
import com.signal.nas.NasPaths
import com.signal.nas.NowPlaying
import com.signal.nas.PairRequest
import com.signal.nas.PlayKind
import com.signal.sync.BUNDLE_SCHEMA
import com.signal.sync.PushRequest
import com.signal.sync.SyncEvent
import com.signal.sync.SyncFields
import com.signal.sync.SyncItem
import com.signal.sync.SyncPaths
import com.signal.sync.SyncScope
import com.signal.sync.SyncType
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Backup logins (PLAN §9.1): the companion's word on who's on an account, and taking one back for its owner. */
class LoginClaimsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val devices = MemoryDeviceStore()
    private val companion = Companion(
        Config(port = 0, db = null, secretKey = "test-key", dataDir = Files.createTempDirectory("signal-claims").toFile().path, webDir = "missing"),
        deviceStore = devices,
        companionStore = MemoryCompanionStore(),
        syncStoreOverride = MemorySyncStore(),
        buildGuideOnChange = false,
    )

    // Main's own source, and the Parents source that lists Main's login as a backup.
    private val home = Source(id = "home", name = "Home", kind = SourceKind.XTREAM, url = "http://127.0.0.1:1", username = "home-user", password = "ph")
    private val parents = Source(
        id = "parents", name = "Parents", kind = SourceKind.XTREAM, url = "http://127.0.0.1:1", username = "parents-user", password = "pp",
        accounts = listOf(SourceAccount("p2", "Parents 2", "parents-2", "pp2"), SourceAccount("h", "Home", "home-user", "ph", backup = true)),
    )

    private fun paired(id: String, name: String): String {
        val started = companion.pairings.start(PairRequest(id, name, "Test TV", "1.2.5"))!!
        companion.pairings.approve(started.code, devices, null)
        return companion.pairings.status(started.pairingId).apiKey!!
    }

    private suspend fun HttpClient.push(key: String) {
        val items = listOf(home, parents).map { SyncItem(SyncType.SOURCE, it.id, SyncScope.HOUSEHOLD, fields = SyncFields.source(it, 0)) }
        val r = post(SyncPaths.PUSH) {
            header(HttpHeaders.Authorization, "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PushRequest.serializer(), PushRequest(BUNDLE_SCHEMA, items)))
        }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
    }

    private suspend fun HttpClient.play(key: String, playing: NowPlaying) {
        val r = post(NasPaths.PLAYING) {
            header(HttpHeaders.Authorization, "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(NowPlaying.serializer(), playing))
        }
        assertEquals(HttpStatusCode.NoContent, r.status)
    }

    private suspend fun HttpClient.inUse(key: String, source: String, account: String): LoginUse =
        json.decodeFromString(get("${NasPaths.LOGIN_IN_USE}?source=$source&account=$account") { header(HttpHeaders.Authorization, "Bearer $key") }.bodyAsText())

    @Test fun aBackupIsInUseWhenAnythingElsePlaysOnItsAccount() = testApplication {
        application { signalModule(companion) }
        val shield = paired("d-shield", "Shield")
        val basement = paired("d-basement", "Basement")
        client.push(shield)
        assertFalse(client.inUse(basement, "parents", "h").inUse)
        // The Shield plays from Main's own source: the same account as Parents' backup.
        client.play(shield, NowPlaying("home", SourceAccount.MAIN, PlayKind.LIVE, "1", "Fox 32"))
        val use = client.inUse(basement, "parents", "h")
        assertTrue(use.inUse)
        assertEquals("Shield", use.by)
        // Another login of Parents isn't affected, and a device isn't in its own way.
        assertFalse(client.inUse(basement, "parents", "p2").inUse)
        assertFalse(client.inUse(shield, "home", SourceAccount.MAIN).inUse)
    }

    @Test fun theOwnerStartingTellsTheBorrowerToGiveItBack() = testApplication {
        application { signalModule(companion) }
        val shield = paired("d-shield", "Shield")
        val basement = paired("d-basement", "Basement")
        client.push(shield)
        client.play(basement, NowPlaying("parents", "h", PlayKind.LIVE, "2", "ESPN"))
        coroutineScope {
            val event = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { companion.events.first { it.kind == SyncEvent.RECLAIM } } }
            client.play(shield, NowPlaying("home", SourceAccount.MAIN, PlayKind.LIVE, "1", "Fox 32"))
            val e = event.await()
            assertEquals("parents", e.sourceId)
            assertEquals("h", e.accountId)
        }
    }

    @Test fun aBorrowerOnTheSourcesOwnLoginIsLeftAlone() = testApplication {
        application { signalModule(companion) }
        val shield = paired("d-shield", "Shield")
        val basement = paired("d-basement", "Basement")
        client.push(shield)
        client.play(basement, NowPlaying("parents", "p2", PlayKind.LIVE, "2", "ESPN"))
        var reclaims = 0
        coroutineScope {
            val watcher = async(start = CoroutineStart.UNDISPATCHED) { companion.events.collect { if (it.kind == SyncEvent.RECLAIM) reclaims++ } }
            client.play(shield, NowPlaying("home", SourceAccount.MAIN, PlayKind.LIVE, "1", "Fox 32"))
            watcher.cancel()
        }
        assertEquals(0, reclaims)
    }
}

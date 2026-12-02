package com.audipp.server

import com.audipp.server.OwnershipTest.Companion.token
import com.audipp.server.OwnershipTest.Companion.verifier
import com.audipp.server.OwnershipTest.Companion.issuer
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.server.testing.*
import io.ktor.utils.io.ByteReadChannel
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val syncPath = "/v1/sync/batches"
private val trackId = UUID.fromString("62662685-cbf4-44fb-8eaf-0bdcf8862ad8")

internal fun syncEvent(
    type: String, entity: String, payload: String, id: UUID = UUID.randomUUID(),
    base: Long = 0, epoch: Long = 0, operation: String = "upsert",
) = """{"event_id":"$id","entity_type":"$type","entity_id":"$entity","operation":"$operation","base_revision":$base,"history_epoch":$epoch,"payload":$payload}"""

internal fun syncBatch(device: UUID, vararg events: String): String {
    val items = events.joinToString(",")
    return """{"device_id":"$device","events":[$items]}"""
}

class SyncPushTest {
    companion object {
        private lateinit var pg: EmbeddedPostgres
        private lateinit var database: Database

        @JvmStatic @BeforeClass fun startPostgres() {
            pg = EmbeddedPostgres.builder().setPort(0).start()
            database = Database(pg.postgresDatabase)
            runBlocking { database.migrate() }
        }

        @JvmStatic @AfterClass fun stopPostgres() {
            if (::pg.isInitialized) pg.close()
        }
    }

    @Before fun clearSync() =
        execute("TRUNCATE sync_events, history_epochs, history_tombstones, devices, identities, users")

    @Test fun `batch accepts 100 events and exactly 1 MiB UTF-8 including streamed requests`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device)
        val events = Array(101) { profile() }
        assertEquals(100, client.push(device, *events.take(100).toTypedArray()).revisions().size)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.push(device, *events).status)

        val json = syncBatch(device, profile(name = "音楽")).encodeToByteArray()
        val exact = json.copyOf(SYNC_MAX_BODY_BYTES).apply { fill(32, json.size) }
        fun stream(bytes: ByteArray): OutgoingContent = object : OutgoingContent.ReadChannelContent() {
            override val contentType = ContentType.Application.Json
            override fun readFrom() = ByteReadChannel(bytes)
        }
        assertEquals(1, client.sendPush(stream(exact)).revisions().size)
        val oversized = exact + byteArrayOf(32)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.sendPush(oversized).status)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.sendPush(stream(oversized)).status)
        assertEquals(101L, dataCount())
    }

    @Test fun `preset and playlist names can contain ordinary words and punctuation`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device)
        for (name in listOf("Basic EQ", "Basic 2026-11-21", "Basic 2026-11-21-remaster")) {
            val preset = syncEvent("audio_preset", UUID.randomUUID().toString(), """{"name":"$name"}""")
            assertEquals(1, client.push(device, preset).revisions().size)
        }
        for (name in listOf("NFS: Heat OST", "Big Data: Remix", "Data:Remix, Vol 2")) {
            val playlist = syncEvent("playlist", UUID.randomUUID().toString(), """{"name":"$name","tracks":[]}""")
            assertEquals(1, client.push(device, playlist).revisions().size)
        }
        assertEquals(6L, dataCount())
    }

    @Test fun `malformed input or disallowed source anywhere in a batch stores nothing`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device, history = true)
        val first = profile()
        val invalid = listOf(
            profile().replace("\"base_revision\":0", "\"base_revision\":-1"),
            profile().replace("\"base_revision\":0", "\"base_revision\":\"0\""),
            profile().replace("\"base_revision\":0", "\"base_revision\":9223372036854775808"),
            profile().replace("\"base_revision\":0", "\"base_revision\":0,\"base_revision\":0"),
            profile().replace("\"base_revision\":0", "\"user_id\":\"other\",\"base_revision\":0"),
            profile(name = "content://private/library"),
            profile(name = "Source HTTPS://private/library"),
            profile(name = "content:/private/library"),
            profile(name = "file:/private/library"),
            profile(name = "data:text/plain,fixture"),
            profile(name = "data:;base64,Zml4dHVyZQ=="),
            profile(name = "data:;charset=UTF-8;base64,Zml4dHVyZQ=="),
            profile(name = "data:,fixture"),
            profile(name = "\\uD800"),
            syncEvent("profile", UUID.randomUUID().toString(), """{"name":"DAC","token":"fixture-secret"}"""),
            history(UUID.randomUUID()).replace("2026-11-20T07:00:00Z", "invalidZ"),
            history(UUID.randomUUID()).replace("\"track_id\":", "\"uri\":\"content://private/library\",\"track_id\":"),
            consent("cloud_sync"),
        )
        for (last in invalid) {
            val response = client.push(device, first, last)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("""{"error":"invalid_request"}""", response.bodyAsText())
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        }
        for (body in listOf("", " ", "null", "[]", syncBatch(device), syncBatch(device, first) + "{}")) {
            assertEquals(HttpStatusCode.BadRequest, client.sendPush(body).status)
        }
        assertEquals(HttpStatusCode.BadRequest, client.sendPush(byteArrayOf(-1)).status)
        assertEquals(HttpStatusCode.BadRequest, client.sendPush(syncBatch(device, first), query = "?cursor=obsolete").status)

        val forbidden = client.push(device, first, history(UUID.randomUUID(), source = "provider"))
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        assertEquals("""{"error":"forbidden"}""", forbidden.bodyAsText())
        assertEquals(0L, dataCount())
    }

    @Test fun `registered device user scope and current explicit consent are required for new data`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        val event = profile()
        val unauthenticated = client.sendPush(syncBatch(device, event), subject = null)
        assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
        assertTrue(unauthenticated.headers[HttpHeaders.WWWAuthenticate]?.startsWith("Bearer") == true)
        assertEquals(HttpStatusCode.Forbidden, client.push(device, event, subject = "bob").status)
        assertEquals(HttpStatusCode.Forbidden, client.push(UUID.randomUUID(), event).status)
        assertEquals(HttpStatusCode.Forbidden, client.push(device, event).status)

        val grant = client.push(device, consent("cloud_sync")).revisions().single()
        assertEquals(HttpStatusCode.Forbidden, client.push(device, history(UUID.randomUUID())).status)
        val accepted = client.push(device, event).revisions()
        client.push(device, consent("cloud_sync", granted = false, base = grant)).revisions()
        assertEquals(HttpStatusCode.Forbidden, client.push(device, profile()).status)
        assertEquals(accepted, client.push(device, event).revisions())

        val bob = client.register("bob")
        client.enableSync(bob, subject = "bob")
        assertNotEquals(accepted, client.push(bob, event, subject = "bob").revisions())
        assertEquals(2L, dataCount())
        execute("UPDATE users SET active = false")
        assertEquals(HttpStatusCode.Forbidden, client.push(device, event).status)
    }

    @Test fun `exact duplicates replay per position but ID reuse and stale revisions roll back the batch`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device)
        val entity = UUID.randomUUID().toString()
        val id = UUID.randomUUID()
        val first = syncEvent("profile", entity, """{"name":"DAC A"}""", id)
        val changed = syncEvent("profile", entity, """{"name":"DAC B"}""", id)
        val pending = profile()
        client.push(device, first, changed).assertConflict("event_id_conflict")
        assertEquals(0L, dataCount())

        val replay = JsonObject(Json.parseToJsonElement(first).jsonObject.toList().asReversed().toMap()).toString()
        val revisions = client.push(device, first, replay).revisions()
        assertEquals(revisions[0], revisions[1])
        client.push(device, pending, changed).assertConflict("event_id_conflict")
        assertEquals(1L, dataCount())
        assertEquals(listOf(revisions[0]), client.push(device, replay).revisions())

        val update = syncEvent("profile", entity, """{"name":"DAC v2"}""", base = revisions[0])
        val competing = syncEvent("profile", entity, """{"name":"DAC v3"}""", base = revisions[0])
        client.push(device, update, competing).assertConflict("revision_conflict")
        assertEquals(1L, dataCount())
        val revision = client.push(device, update).revisions().single()
        client.push(device, competing).assertConflict("revision_conflict")
        assertEquals(listOf(revision), client.push(device, update).revisions())

        val deletion = syncEvent("profile", entity, "null", base = revision, operation = "delete")
        client.push(device, deletion).revisions()
        client.push(device, syncEvent("profile", entity, """{"name":"old device"}""")).assertConflict("revision_conflict")
        assertEquals(3L, dataCount())
    }

    @Test fun `concurrent devices sharing a user serialize conflicting writes and retried results`() = testApplication {
        application { ownershipApi(database, verifier) }
        val first = client.register()
        val second = client.register()
        client.enableSync(first)
        val entity = UUID.randomUUID().toString()
        val commands = listOf(first to profile(entity, "A"), second to profile(entity, "B"))
        coroutineScope {
            val responses = commands.map { (device, event) -> async { client.push(device, event) } }.awaitAll()
            val winner = responses.indexOfFirst { it.status == HttpStatusCode.OK }
            assertTrue(winner >= 0)
            responses[1 - winner].assertConflict("revision_conflict")
            val (device, event) = commands[winner]
            val (otherDevice, _) = commands[1 - winner]
            val original = responses[winner].revisions()
            val replays = List(2) { async { client.push(device, event).revisions() } }.awaitAll()
            assertTrue(replays.all { it == original })
            client.push(otherDevice, event).assertConflict("event_id_conflict")
        }
        assertEquals(1L, dataCount())
    }

    @Test fun `history deletion erases payloads and hashes and rejects deleted receipts`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device, history = true)
        val owner = Json.parseToJsonElement(client.get("/v1/me") { bearerAuth(token()) }.bodyAsText())
        val userId = UUID.fromString(owner.jsonObject.getValue("user_id").jsonPrimitive.content)
        val originalId = UUID.randomUUID()
        val original = history(originalId)
        assertEquals(1, client.push(device, original).revisions().size)
        val tombstoned = UUID.randomUUID()
        database.tombstoneHistory(userId, tombstoned)
        client.push(device, history(tombstoned)).assertConflict("history_deleted")

        assertEquals(1L, database.advanceHistoryEpoch(userId, 0))
        assertEquals(1L, database.advanceHistoryEpoch(userId, 0))
        assertEquals(0L, scalar("SELECT count(*) FROM sync_events WHERE entity_type = 'history' AND (payload IS NOT NULL OR request_sha256 IS NOT NULL)"))
        client.push(device, original).assertConflict("history_deleted")
        client.push(device, original.replace("\"history_epoch\":0", "\"history_epoch\":1"))
            .assertConflict("history_deleted")
        client.push(device, profile(), history(UUID.randomUUID())).assertConflict("history_epoch_conflict")
        client.push(device, history(originalId)).assertConflict("history_epoch_conflict")
        client.push(device, history(originalId, epoch = 1)).assertConflict("revision_conflict")
        client.push(device, history(tombstoned, epoch = 1)).assertConflict("history_deleted")
        val currentId = UUID.randomUUID()
        val current = history(currentId, epoch = 1)
        assertEquals(1, client.push(device, current).revisions().size)
        assertEquals(2L, dataCount())
        database.tombstoneHistory(userId, currentId)
        database.tombstoneHistory(userId, currentId)
        client.push(device, current).assertConflict("history_deleted")
        client.push(device, current.replace("\"listened_ms\":2000", "\"listened_ms\":3000"))
            .assertConflict("history_deleted")
        client.push(device, history(currentId, epoch = 1)).assertConflict("history_deleted")
        assertEquals(0L, scalar("SELECT count(*) FROM sync_events WHERE entity_type = 'history' AND (payload IS NOT NULL OR request_sha256 IS NOT NULL)"))
        assertEquals(2L, scalar("SELECT count(*) FROM history_tombstones"))
    }

    @Test fun `database timeout after first write rolls back and the same batch recovers`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device)
        val blocked = UUID.randomUUID()
        val batch = syncBatch(device, profile(), profile(blocked.toString()))
        withSlowInsert(blocked) {
            val failed = client.sendPush(batch)
            assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
            assertEquals("1", failed.headers[HttpHeaders.RetryAfter])
            assertEquals("""{"error":"temporarily_unavailable"}""", failed.bodyAsText())
            assertEquals(0L, dataCount())
        }
        val accepted = client.sendPush(batch).revisions()
        assertEquals(2, accepted.size)
        assertEquals(accepted, client.sendPush(batch).revisions())
        assertEquals(2L, dataCount())
    }

    @Test fun `cancelling push during a JDBC write leaves no events and allows retry`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device)
        val blocked = UUID.randomUUID()
        val batch = syncBatch(device, profile(), profile(blocked.toString()))
        val identity = Identity(issuer, "alice")
        withSlowInsert(blocked, seconds = 1) {
            coroutineScope {
                val job = launch { database.pushSync(identity, parseSyncBatch(batch)) }
                try {
                    withTimeout(2_000) {
                        while (scalar("SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'PgSleep'") == 0L) {
                            delay(10)
                        }
                    }
                } finally {
                    job.cancelAndJoin()
                }
            }
            assertEquals(0L, dataCount())
        }
        assertEquals(2, client.sendPush(batch).revisions().size)
    }

    @Test fun `busy returns retry-after without changing the batch and retries when a permit returns`() = testApplication {
        val admission = Semaphore(1, acquiredPermits = 1)
        application { ownershipApi(database, verifier, admission) }
        val device = client.register()
        val command = consent("cloud_sync")
        val busy = client.push(device, command)
        assertEquals(HttpStatusCode.TooManyRequests, busy.status)
        assertEquals("1", busy.headers[HttpHeaders.RetryAfter])
        assertEquals("""{"error":"try_later"}""", busy.bodyAsText())
        assertEquals(0L, scalar("SELECT count(*) FROM sync_events"))
        admission.release()
        assertEquals(1, client.push(device, command).revisions().size)
    }

    @Test fun `pull rejects foreign modified and expired cursors and keeps results private`() = testApplication {
        val now = AtomicReference(Instant.parse("2026-11-20T07:00:00Z"))
        application { ownershipApi(database, verifier, Semaphore(8), SyncCursorCodec(now::get)) }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/sync").status)
        client.pull().assertError(HttpStatusCode.Forbidden, "forbidden")
        val alice = client.register()
        val bob = client.register("bob")
        client.enableSync(alice)
        client.enableSync(bob, subject = "bob")
        val privateEntity = UUID.randomUUID().toString()
        client.push(alice, profile(privateEntity)).revisions()
        val cursor = client.pull().page().cursor
        assertFalse(client.pull(subject = "bob").page().events.any { it["entity_id"]?.jsonPrimitive?.content == privateEntity })
        client.pull(cursor, subject = "bob").assertError(HttpStatusCode.Forbidden, "forbidden")
        val modified = (if (cursor.first() == 'A') 'B' else 'A') + cursor.drop(1)
        client.pull(modified).assertError(HttpStatusCode.Gone, "cursor_expired")
        client.pull("obsolete").assertError(HttpStatusCode.BadRequest, "invalid_request")
        for (query in listOf("?cursor=", "?cursor=$cursor&cursor=$cursor", "?user_id=bob")) {
            client.get("/v1/sync$query") { bearerAuth(token()) }
                .assertError(HttpStatusCode.BadRequest, "invalid_request")
        }
        now.updateAndGet { it.plusSeconds(86_399) }
        assertTrue(client.pull(cursor).page().events.isEmpty())
        now.updateAndGet { it.plusSeconds(1) }
        client.pull(cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        assertTrue(client.pull().page().events.any { it.getValue("entity_id").jsonPrimitive.content == privateEntity })
    }

    @Test fun `pull pages hold the revision ceiling across concurrent writes and timeout retries`() = testApplication {
        application { ownershipApi(database, verifier) }
        val reader = client.register()
        val writer = client.register()
        val grant = client.push(reader, consent("cloud_sync")).revisions().single()
        val lastEntity = UUID.randomUUID().toString()
        val initial = client.push(reader, *Array(99) { profile() }, profile(lastEntity, "original")).revisions()

        val first = client.pull().page()
        assertEquals(listOf(grant) + initial.take(99), first.revisions)
        assertTrue(first.hasMore)

        pg.postgresDatabase.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.execute("SELECT 1 FROM users FOR UPDATE") }
            val blocked = client.pull(first.cursor)
            blocked.assertError(HttpStatusCode.ServiceUnavailable, "temporarily_unavailable")
            assertEquals("1", blocked.headers[HttpHeaders.RetryAfter])
            connection.rollback()
        }

        val update = syncEvent("profile", lastEntity, """{"name":"new"}""", base = initial.last())
        val next = client.push(writer, update, profile()).revisions()
        val second = client.pull(first.cursor).page()
        assertFalse(second.hasMore)
        assertEquals(listOf(initial.last()), second.revisions)
        assertEquals("original", second.events.single().getValue("payload").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(second.events, client.pull(first.cursor).page().events)

        val delta = client.pull(second.cursor).page()
        assertEquals(next, delta.revisions)
        assertFalse(delta.hasMore)
        assertTrue(client.pull(delta.cursor).page().events.isEmpty())
    }

    @Test fun `pull pages split at the UTF-8 payload budget and return an oversized first event alone`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        val grant = client.push(device, consent("cloud_sync")).revisions().single()
        val budget = 512 * 1024
        val nameBytes = budget - """{"granted": true, "version": 1}""".length - """{"name": ""}""".length
        val exactName = "曲".repeat(nameBytes / 3) + "x".repeat(nameBytes % 3)
        val exact = client.push(device, profile(name = exactName)).revisions().single()
        val beforeLarge = client.push(device, profile()).revisions().single()
        val large = client.push(device, profile(name = "曲".repeat(budget / 3 + 1))).revisions().single()
        val afterLarge = client.push(device, profile()).revisions().single()

        val first = client.pull().page()
        assertEquals(listOf(grant, exact), first.revisions)
        assertTrue(first.hasMore)
        assertTrue(first.events.last().getValue("payload").jsonObject.getValue("name").jsonPrimitive.content == exactName)
        val second = client.pull(first.cursor).page()
        assertEquals(listOf(beforeLarge), second.revisions)
        assertTrue(second.hasMore)
        val third = client.pull(second.cursor).page()
        assertEquals(listOf(large), third.revisions)
        assertTrue(third.hasMore)
        val last = client.pull(third.cursor).page()
        assertEquals(listOf(afterLarge), last.revisions)
        assertFalse(last.hasMore)
        assertTrue(client.pull(last.cursor).page().events.isEmpty())
    }

    @Test fun `pull returns retry-after at capacity independently of push and releases the permit`() = testApplication {
        val admission = Semaphore(1, acquiredPermits = 1)
        application { ownershipApi(database, verifier, Semaphore(8), pullAdmission = admission) }
        val device = client.register()
        val busy = client.pull()
        busy.assertError(HttpStatusCode.TooManyRequests, "try_later")
        assertEquals("1", busy.headers[HttpHeaders.RetryAfter])
        val grant = client.push(device, consent("cloud_sync")).revisions().single()

        admission.release()
        client.pull(subject = "bob").assertError(HttpStatusCode.Forbidden, "forbidden")
        val page = client.pull().page()
        assertEquals(listOf(grant), page.revisions)
        assertTrue(client.pull(page.cursor).page().events.isEmpty())
    }

    @Test fun `history erasure during paging requires full sync with retained tombstones and generation`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        client.enableSync(device, history = true)
        val owner = UUID.fromString(client.get("/v1/me") { bearerAuth(token()) }.bodyAsText().json()
            .getValue("user_id").jsonPrimitive.content)
        val individuallyDeleted = UUID.randomUUID()
        val globallyDeleted = UUID.randomUUID()
        client.push(device, history(individuallyDeleted), history(globallyDeleted)).revisions()
        val initial = client.pull().page()
        assertTrue(initial.events.none { it.getValue("type").jsonPrimitive.content == "history_epoch" })
        val checkpoint = initial.cursor

        val deletedProfile = UUID.randomUUID().toString()
        val original = client.push(device, profile(deletedProfile), *Array(99) { profile() }).revisions().first()
        val removal = syncEvent("profile", deletedProfile, "null", base = original, operation = "delete")
        val removedAt = client.push(device, removal).revisions().single()
        val partial = client.pull().page()
        assertTrue(partial.hasMore)
        assertTrue(partial.events.any { it["entity_id"]?.jsonPrimitive?.content == individuallyDeleted.toString() })

        database.tombstoneHistory(owner, individuallyDeleted)
        client.pull(partial.cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        val beforeEpoch = client.pull().page()
        assertTrue(beforeEpoch.hasMore)
        assertEquals(1L, database.advanceHistoryEpoch(owner, 0))
        client.pull(beforeEpoch.cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        val currentHistory = UUID.randomUUID()
        val currentAt = client.push(device, history(currentHistory, epoch = 1)).revisions().single()

        val first = client.pull().page()
        assertEquals(100, first.events.size)
        assertTrue(first.hasMore)
        val last = client.pull(first.cursor).page()
        assertFalse(last.hasMore)
        val events = first.events + last.events
        assertEquals(105, events.size)
        val revisions = first.revisions + last.revisions
        assertEquals(revisions.distinct().sorted(), revisions)
        assertTrue(original !in revisions)
        val removed = events.single { it["entity_id"]?.jsonPrimitive?.content == deletedProfile }
        assertEquals(removedAt, removed.getValue("server_revision").jsonPrimitive.long)
        assertEquals("delete", removed.getValue("operation").jsonPrimitive.content)
        assertEquals(JsonNull, removed.getValue("payload"))
        val tombstone = events.single { it.getValue("type").jsonPrimitive.content == "history_tombstone" }
        assertEquals(individuallyDeleted.toString(), tombstone.getValue("entity_id").jsonPrimitive.content)
        assertEquals(setOf("type", "entity_id", "server_revision"), tombstone.keys)
        val epoch = events.single { it.getValue("type").jsonPrimitive.content == "history_epoch" }
        assertEquals(1L, epoch.getValue("history_epoch").jsonPrimitive.long)
        val restoredHistory = events.single { it["entity_type"]?.jsonPrimitive?.content == "history" }
        assertEquals(currentHistory.toString(), restoredHistory.getValue("entity_id").jsonPrimitive.content)
        assertEquals(currentAt, restoredHistory.getValue("server_revision").jsonPrimitive.long)
        assertFalse(events.any { "request_sha256" in it || "device_id" in it })

        val deltaStart = client.pull(checkpoint).page()
        assertTrue(deltaStart.hasMore)
        val deltaEnd = client.pull(deltaStart.cursor).page()
        assertFalse(deltaEnd.hasMore)
        assertEquals(listOf(removed, tombstone, epoch, restoredHistory), deltaEnd.events)
        client.push(device, history(individuallyDeleted, epoch = 1)).assertConflict("history_deleted")
        client.push(device, history(UUID.randomUUID())).assertConflict("history_epoch_conflict")
    }

    @Test fun `withdrawal blocks continued pull and history regrant requires a new baseline`() = testApplication {
        application { ownershipApi(database, verifier) }
        val device = client.register()
        val (cloud, historyGrant) = client.push(device, consent("cloud_sync"), consent("history_sync")).revisions()
        client.push(device, history(UUID.randomUUID())).revisions()
        val before = client.pull().page()
        client.push(device, *Array(100) { profile() }).revisions()
        val partial = client.pull().page()
        assertTrue(partial.hasMore)
        val revoked = client.push(device, consent("history_sync", granted = false, base = historyGrant)).revisions().single()
        client.pull(partial.cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        client.pull(before.cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        val first = client.pull().page()
        val last = client.pull(first.cursor).page()
        assertTrue((first.events + last.events).none { it["entity_type"]?.jsonPrimitive?.content == "history" })

        client.push(device, consent("history_sync", base = revoked)).revisions()
        client.pull(last.cursor).assertError(HttpStatusCode.Gone, "cursor_expired")
        assertTrue(client.pull().page().events.any { it["entity_type"]?.jsonPrimitive?.content == "history" })
        client.push(device, consent("cloud_sync", granted = false, base = cloud)).revisions()
        client.pull().assertError(HttpStatusCode.Forbidden, "forbidden")
        client.pull(last.cursor).assertError(HttpStatusCode.Forbidden, "forbidden")
    }

    private suspend fun HttpClient.pull(cursor: String? = null, subject: String = "alice") = get("/v1/sync") {
        bearerAuth(token(subject))
        if (cursor != null) parameter("cursor", cursor)
    }

    private data class Page(val events: List<JsonObject>, val cursor: String, val hasMore: Boolean) {
        val revisions get() = events.map { it.getValue("server_revision").jsonPrimitive.long }
    }

    private fun String.json() = Json.parseToJsonElement(this).jsonObject

    private suspend fun HttpResponse.page(): Page {
        val body = bodyAsText()
        assertEquals(body, HttpStatusCode.OK, status)
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        val json = body.json()
        return Page(json.getValue("events").jsonArray.map { it.jsonObject },
            json.getValue("cursor").jsonPrimitive.content, json.getValue("has_more").jsonPrimitive.boolean)
    }

    private suspend fun HttpResponse.assertError(expected: HttpStatusCode, code: String) {
        assertEquals(expected, status)
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        assertEquals("""{"error":"$code"}""", bodyAsText())
    }

    private suspend fun HttpClient.register(subject: String = "alice"): UUID = UUID.randomUUID().also { id ->
        val response = post("/v1/auth/session") {
            bearerAuth(token(subject))
            contentType(ContentType.Application.Json)
            setBody("""{"device_id":"$id"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    private suspend fun HttpClient.enableSync(device: UUID, history: Boolean = false, subject: String = "alice") {
        val grants = if (history) arrayOf(consent("cloud_sync"), consent("history_sync")) else arrayOf(consent("cloud_sync"))
        assertEquals(grants.size, push(device, *grants, subject = subject).revisions().size)
    }

    private suspend fun HttpClient.push(device: UUID, vararg events: String, subject: String = "alice") =
        sendPush(syncBatch(device, *events), subject)

    private suspend inline fun <reified T : Any> HttpClient.sendPush(body: T, subject: String? = "alice", query: String = "") =
        post(syncPath + query) {
            if (subject != null) bearerAuth(token(subject))
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.revisions(): List<Long> {
        val body = bodyAsText()
        assertEquals(body, HttpStatusCode.OK, status)
        return Json.parseToJsonElement(body).jsonObject.getValue("results").jsonArray.map {
            assertEquals(setOf("event_id", "server_revision"), it.jsonObject.keys)
            it.jsonObject.getValue("server_revision").jsonPrimitive.long
        }
    }

    private suspend fun HttpResponse.assertConflict(code: String) {
        assertEquals(HttpStatusCode.Conflict, status)
        assertEquals("""{"error":"$code"}""", bodyAsText())
    }

    private fun consent(key: String, granted: Boolean = true, base: Long = 0) =
        syncEvent("consent", key, """{"version":1,"granted":$granted}""", base = base)

    private fun profile(entity: String = UUID.randomUUID().toString(), name: String = "DAC") =
        syncEvent("profile", entity, """{"name":"$name"}""")

    private fun history(entity: UUID, epoch: Long = 0, source: String = "local") = syncEvent(
        "history", entity.toString(),
        """{"track":{"track_id":"$trackId","source":"$source"},"started_at":"2026-11-20T07:00:00Z","listened_ms":2000}""",
        epoch = epoch,
    )

    private suspend fun withSlowInsert(entity: UUID, seconds: Int = 3, test: suspend () -> Unit) {
        execute("""
            CREATE FUNCTION fixture_slow_insert() RETURNS trigger LANGUAGE plpgsql AS '
            BEGIN
                IF NEW.entity_id = ''$entity'' THEN PERFORM pg_sleep($seconds); END IF;
                RETURN NEW;
            END;';
            CREATE TRIGGER fixture_slow_insert BEFORE INSERT ON sync_events
                FOR EACH ROW EXECUTE FUNCTION fixture_slow_insert()
        """.trimIndent())
        try {
            test()
        } finally {
            execute("DROP TRIGGER fixture_slow_insert ON sync_events; DROP FUNCTION fixture_slow_insert()")
        }
    }

    private fun dataCount(): Long = scalar("SELECT count(*) FROM sync_events WHERE entity_type <> 'consent'")

    private fun scalar(sql: String): Long = pg.postgresDatabase.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

    private fun execute(sql: String) {
        pg.postgresDatabase.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }
}

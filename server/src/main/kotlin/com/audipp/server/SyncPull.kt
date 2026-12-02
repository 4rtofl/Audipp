package com.audipp.server

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.sql.Connection
import java.util.UUID

private const val PAGE_SIZE = 100
private const val PAGE_PAYLOAD_BYTES = 512 * 1024

@Serializable
internal data class SyncPage(
    val events: List<PullEvent>,
    val cursor: String,
    val has_more: Boolean,
)

@Serializable
internal sealed interface PullEvent {
    val server_revision: Long

    @Serializable
    @SerialName("event")
    data class Event(
        override val server_revision: Long,
        val event_id: String,
        val entity_type: String,
        val entity_id: String,
        val operation: String,
        val base_revision: Long,
        val history_epoch: Long,
        val payload: JsonElement?,
    ) : PullEvent

    @Serializable
    @SerialName("history_epoch")
    data class HistoryEpoch(override val server_revision: Long, val history_epoch: Long) : PullEvent

    @Serializable
    @SerialName("history_tombstone")
    data class HistoryTombstone(override val server_revision: Long, val entity_id: String) : PullEvent
}

internal suspend fun Database.pullSync(identity: Identity, cursor: SyncCursor?, cursors: SyncCursorCodec): SyncPage =
    transaction { connection ->
        // FOR SHARE pairs with the push/deletion owner lock so revision allocation and commit cannot straddle the read.
        val owner = UUID.fromString(resolve(connection, identity).user_id)
        if (cursor != null) {
            if (cursor.owner != owner) throw Forbidden()
            cursors.checkExpiration(cursor)
        }
        val cloud = connection.syncConsent(owner, "cloud_sync")
        if (!cloud.granted) throw Forbidden()
        val history = connection.syncConsent(owner, "history_sync")
        val (latest, deletion) = connection.syncRevisions(owner)
        val upper = cursor?.upper ?: latest
        val after = cursor?.after ?: 0L
        val full = cursor == null || cursor.full

        // Erasure must invalidate a staged page, and a change in history visibility can require rebuilding it.
        if (cursor?.upper != null) {
            if (maxOf(deletion, cloud.revision, history.revision) > upper) throw SyncCursorExpired()
        } else if (cursor != null && history.revision > after) {
            throw SyncCursorExpired()
        }

        val (events, more) = connection.syncPage(owner, after, upper, full, history.granted)
        val next = if (more) {
            val expiresAt = cursor?.takeIf { it.upper != null }?.expiresAt ?: cursors.expiration()
            SyncCursor(owner, events.last().server_revision, upper, full, expiresAt)
        } else {
            SyncCursor(owner, upper, null, false, cursors.expiration())
        }
        SyncPage(events, cursors.encode(next), more)
    }

private fun Connection.syncRevisions(owner: UUID): Pair<Long, Long> = prepareStatement("""
    SELECT COALESCE((SELECT MAX(server_revision) FROM sync_events WHERE user_id = ?), 0),
           GREATEST(
               COALESCE((SELECT server_revision FROM history_epochs WHERE user_id = ?), 0),
               COALESCE((SELECT MAX(server_revision) FROM history_tombstones WHERE user_id = ?), 0)
           )
""".trimIndent()).use {
    for (parameter in 1..3) it.setObject(parameter, owner)
    it.executeQuery().use { rows ->
        check(rows.next())
        val deletion = rows.getLong(2)
        maxOf(rows.getLong(1), deletion) to deletion
    }
}

private data class PageRows(val events: List<PullEvent>, val hasMore: Boolean)

private fun Connection.syncPage(owner: UUID, after: Long, upper: Long, full: Boolean, history: Boolean): PageRows =
    prepareStatement("""
        WITH scope AS (SELECT ?::uuid AS user_id, ?::bigint AS after_revision, ?::bigint AS upper_revision)
        SELECT 'event' AS kind, e.server_revision, e.event_id, e.entity_type, e.entity_id, e.operation,
               e.base_revision, e.history_epoch, e.payload
        FROM sync_events e JOIN scope s USING (user_id)
        WHERE e.server_revision > s.after_revision AND e.server_revision <= s.upper_revision
          AND (e.entity_type <> 'history' OR (? AND e.payload IS NOT NULL))
          AND (NOT ? OR NOT EXISTS (
              SELECT 1 FROM sync_events newer
              WHERE newer.user_id = e.user_id AND newer.entity_type = e.entity_type AND newer.entity_id = e.entity_id
                AND newer.server_revision > e.server_revision AND newer.server_revision <= s.upper_revision
          ))
        UNION ALL
        SELECT 'history_epoch', h.server_revision, NULL, NULL, NULL, NULL, NULL, h.history_epoch, NULL
        FROM history_epochs h JOIN scope s USING (user_id)
        WHERE h.server_revision > s.after_revision AND h.server_revision <= s.upper_revision
        UNION ALL
        SELECT 'history_tombstone', t.server_revision, NULL, NULL, t.entity_id::text, NULL, NULL, NULL, NULL
        FROM history_tombstones t JOIN scope s USING (user_id)
        WHERE t.server_revision > s.after_revision AND t.server_revision <= s.upper_revision
        ORDER BY server_revision LIMIT ?
    """.trimIndent()).use {
        it.setObject(1, owner)
        it.setLong(2, after)
        it.setLong(3, upper)
        it.setBoolean(4, history)
        it.setBoolean(5, full)
        it.setInt(6, PAGE_SIZE + 1)
        // Fetch in batches inside the transaction so JDBC does not buffer all 101 candidate payloads.
        it.fetchSize = 4
        it.executeQuery().use page@{ rows ->
            val events = mutableListOf<PullEvent>()
            var payloadBytes = 0
            while (rows.next()) {
                if (events.size == PAGE_SIZE) return@page PageRows(events, true)
                val payload = rows.getString("payload")
                val bytes = payload?.encodeToByteArray()?.size ?: 0
                if (events.isNotEmpty() && payloadBytes + bytes > PAGE_PAYLOAD_BYTES) {
                    return@page PageRows(events, true)
                }
                payloadBytes += bytes

                val revision = rows.getLong("server_revision")
                events.add(when (rows.getString("kind")) {
                    "history_epoch" -> PullEvent.HistoryEpoch(revision, rows.getLong("history_epoch"))
                    "history_tombstone" -> PullEvent.HistoryTombstone(revision, rows.getString("entity_id"))
                    else -> PullEvent.Event(
                        revision, rows.getString("event_id"), rows.getString("entity_type"), rows.getString("entity_id"),
                        rows.getString("operation"), rows.getLong("base_revision"), rows.getLong("history_epoch"),
                        payload?.let { Json.parseToJsonElement(it) },
                    )
                })
            }
            PageRows(events, false)
        }
    }

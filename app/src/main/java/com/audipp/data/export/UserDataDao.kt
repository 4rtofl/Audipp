package com.audipp.data.export

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import com.audipp.data.db.PlayEventEntity
import com.audipp.data.db.PlaySegmentEntity
import com.audipp.data.db.PlaylistEntity
import com.audipp.data.db.PlaylistItemEntity

internal data class EntryLabel(val entryId: String, val title: String?, val artist: String?)

internal data class TrackLabel(val trackId: String, val title: String?, val artist: String?)

/** 書き出し時点の library.db を、1 つのトランザクションで読んだ結果。 */
internal data class LibrarySnapshot(
    val playlists: List<PlaylistEntity>,
    val items: List<PlaylistItemEntity>,
    val entryLabels: List<EntryLabel>,
    val events: List<PlayEventEntity>,
    val segments: List<PlaySegmentEntity>,
    val trackLabels: List<TrackLabel>,
    val providerItemCount: Int,
)

/** import の判定に必要な ID だけを読んだ結果。 */
internal data class LibraryIds(
    val playlistIds: List<String>,
    val playlistNames: List<String>,
    val entryIds: List<String>,
    val variantIds: List<String>,
    val eventIds: List<String>,
)

// Provider の曲・履歴は保存済みの用途許諾がなく、ランキングと同じく書き出しから外す。
@Dao
internal abstract class UserDataDao {
    @Query("SELECT * FROM playlists ORDER BY name")
    protected abstract suspend fun playlists(): List<PlaylistEntity>

    @Query("""
        SELECT i.* FROM playlist_items AS i
        JOIN track_variants AS v ON v.variant_id = i.variant_id
        JOIN sources AS s ON s.source_id = v.source_id
        WHERE s.kind != 'PROVIDER'
        ORDER BY i.playlist_id, i.ordinal
    """)
    protected abstract suspend fun items(): List<PlaylistItemEntity>

    @Query("""
        SELECT i.entry_id AS entryId, t.title AS title, t.artist_display AS artist
        FROM playlist_items AS i
        JOIN track_variants AS v ON v.variant_id = i.variant_id
        JOIN sources AS s ON s.source_id = v.source_id
        LEFT JOIN tracks AS t ON t.track_id = v.track_id
        WHERE s.kind != 'PROVIDER'
    """)
    protected abstract suspend fun entryLabels(): List<EntryLabel>

    @Query("SELECT * FROM play_events WHERE source_kind != 'PROVIDER' ORDER BY start_utc_ms, play_event_id")
    protected abstract suspend fun events(): List<PlayEventEntity>

    @Query("""
        SELECT s.* FROM play_segments AS s
        JOIN play_events AS e ON e.play_event_id = s.play_event_id
        WHERE e.source_kind != 'PROVIDER'
        ORDER BY s.play_event_id, s.rowid
    """)
    protected abstract suspend fun segments(): List<PlaySegmentEntity>

    @Query("""
        SELECT track_id AS trackId, title, artist_display AS artist FROM tracks
        WHERE track_id IN (SELECT track_id FROM play_events WHERE source_kind != 'PROVIDER')
    """)
    protected abstract suspend fun trackLabels(): List<TrackLabel>

    @Query("""
        SELECT (SELECT COUNT(*) FROM play_events WHERE source_kind = 'PROVIDER') + (
            SELECT COUNT(*) FROM playlist_items AS i
            JOIN track_variants AS v ON v.variant_id = i.variant_id
            JOIN sources AS s ON s.source_id = v.source_id
            WHERE s.kind = 'PROVIDER'
        )
    """)
    protected abstract suspend fun providerItemCount(): Int

    @Query("SELECT playlist_id FROM playlists")
    protected abstract suspend fun playlistIds(): List<String>

    @Query("SELECT name FROM playlists")
    protected abstract suspend fun playlistNames(): List<String>

    @Query("SELECT entry_id FROM playlist_items")
    protected abstract suspend fun entryIds(): List<String>

    @Query("SELECT variant_id FROM track_variants")
    protected abstract suspend fun variantIds(): List<String>

    @Query("SELECT play_event_id FROM play_events")
    protected abstract suspend fun eventIds(): List<String>

    @Insert protected abstract suspend fun insertPlaylists(playlists: List<PlaylistEntity>)
    @Insert protected abstract suspend fun insertItems(items: List<PlaylistItemEntity>)
    @Insert protected abstract suspend fun insertEvents(events: List<PlayEventEntity>)
    @Insert protected abstract suspend fun insertSegments(segments: List<PlaySegmentEntity>)

    @Transaction
    open suspend fun snapshot() = LibrarySnapshot(
        playlists(), items(), entryLabels(), events(), segments(), trackLabels(), providerItemCount(),
    )

    @Transaction
    open suspend fun ids() = LibraryIds(playlistIds(), playlistNames(), entryIds(), variantIds(), eventIds())

    /** 途中で失敗したら全体を戻す。 */
    @Transaction
    open suspend fun insertAll(
        playlists: List<PlaylistEntity>,
        items: List<PlaylistItemEntity>,
        events: List<PlayEventEntity>,
        segments: List<PlaySegmentEntity>,
    ) {
        insertPlaylists(playlists)
        insertItems(items)
        insertEvents(events)
        insertSegments(segments)
    }
}

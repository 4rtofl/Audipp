package com.audipp.data.export

import com.audipp.data.db.LibraryDatabase
import com.audipp.data.db.PlayEventEntity
import com.audipp.data.db.PlaySegmentEntity
import com.audipp.data.db.PlaylistEntity
import com.audipp.data.db.PlaylistItemEntity
import com.audipp.data.device.DeviceProfileStore
import com.audipp.data.preferences.PreferenceStore
import com.audipp.domain.export.ExportedHistory
import com.audipp.domain.export.ExportedPlayEvent
import com.audipp.domain.export.ExportedPlaySegment
import com.audipp.domain.export.ExportedPlaylist
import com.audipp.domain.export.ExportedPlaylistEntry
import com.audipp.domain.export.ExportedDeviceProfiles
import com.audipp.domain.export.ExportedSettings
import com.audipp.domain.export.HistoryDeletion
import com.audipp.domain.export.ImportPlan
import com.audipp.domain.export.LocalUserData
import com.audipp.domain.export.UserDataDocument
import com.audipp.domain.export.isImportable
import com.audipp.domain.export.planImport
import com.audipp.domain.export.toDomain
import com.audipp.domain.export.toExported
import com.audipp.domain.model.VisualizerPreferences
import kotlinx.coroutines.flow.first

/** 書き出しの内容と、含めなかった件数。利用者へ書き出す前に示す。 */
data class ExportBundle(
    val document: UserDataDocument,
    /** 外部サービスの曲を含むプレイリスト項目と再生履歴。 */
    val excludedProviderItems: Int,
    /** 終了時刻のない試行（強制終了などで残ったもの）と、読み込みの規則を満たさない試行（壁時計の巻き戻りなど）。 */
    val excludedHistoryEvents: Int,
    val excludedImpulseResponses: Int,
)

/**
 * 3 つの保管先（library.db、device-profiles.db、設定）をまたぐ書き出しと読み込み。
 * 読み込みは追加だけで、各保管先は 1 つのトランザクションで反映する。保管先の間は原子的でないため、
 * 途中で失敗しても同じファイルを読み込み直せば、反映済みの分は重複として読み飛ばし、残りだけが入る。
 */
class UserDataStore internal constructor(
    private val library: LibraryDatabase,
    private val devices: DeviceProfileStore,
    private val preferences: PreferenceStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao = library.userDataDao()

    suspend fun collect(): ExportBundle {
        val settings = preferences.data.first()
        val snapshot = dao.snapshot()
        val profiles = devices.profiles()
        val labels = snapshot.entryLabels.associateBy { it.entryId }
        val trackLabels = snapshot.trackLabels.associateBy { it.trackId }
        val items = snapshot.items.groupBy { it.playlistId }
        val segments = snapshot.segments.groupBy { it.eventId }
        val exportedEvents = snapshot.events.mapNotNull { event ->
            val label = trackLabels[event.trackId]
            event.toExported(label?.title, label?.artist, segments[event.id].orEmpty())?.takeIf { it.isImportable() }
        }
        val document = UserDataDocument(
            exportedAtUtcMs = clock(),
            settings = ExportedSettings(
                settings.theme, settings.visualizer.enabled, settings.visualizer.framesPerSecond,
            ),
            playlists = snapshot.playlists.map { playlist ->
                ExportedPlaylist(
                    playlist.playlistId, playlist.name, playlist.createdAt, playlist.updatedAt, playlist.revision,
                    items[playlist.playlistId].orEmpty().map {
                        val label = labels[it.entryId]
                        ExportedPlaylistEntry(it.entryId, it.variantId, label?.title, label?.artist)
                    },
                )
            },
            history = ExportedHistory(
                deletionGeneration = HistoryDeletion.NONE.generation,
                events = exportedEvents,
            ),
            deviceProfiles = ExportedDeviceProfiles(
                devices.components().map { it.toExported() },
                profiles.map { it.toExported() },
            ),
        )
        return ExportBundle(
            document, snapshot.providerItemCount, snapshot.events.size - exportedEvents.size,
            profiles.sumOf { it.presets.count { p -> p.impulseResponseUri != null } },
        )
    }

    suspend fun preview(document: UserDataDocument): ImportPlan = planImport(document, readLocal())

    /** 反映した計画を返す。計画は反映の直前に端末内の状態から作り直す。 */
    suspend fun apply(document: UserDataDocument): ImportPlan {
        val plan = planImport(document, readLocal())
        dao.insertAll(
            plan.playlists.map { PlaylistEntity(it.id, it.name, it.createdAtUtcMs, it.updatedAtUtcMs, it.revision) },
            plan.playlists.flatMap { playlist ->
                playlist.entries.mapIndexed { ordinal, entry ->
                    PlaylistItemEntity(entry.entryId, playlist.id, ordinal, entry.variantId)
                }
            },
            plan.historyEvents.map { it.toEntity() },
            plan.historyEvents.flatMap { event -> event.segments.map { it.toEntity(event.id) } },
        )
        devices.saveAll(plan.components.map { it.toDomain() }, plan.profiles.map { it.toDomain() })
        preferences.restore(
            plan.settings.theme,
            VisualizerPreferences(plan.settings.visualizerEnabled, plan.settings.visualizerFramesPerSecond),
        )
        return plan
    }

    private suspend fun readLocal(): LocalUserData {
        val ids = dao.ids()
        return LocalUserData(
            playlistIds = ids.playlistIds.toSet(),
            playlistNames = ids.playlistNames.toSet(),
            playlistEntryIds = ids.entryIds.toSet(),
            variantIds = ids.variantIds.toSet(),
            historyEventIds = ids.eventIds.toSet(),
            // 端末内の削除世代は #131 が保存する。それまでは削除の記録がない。
            historyDeletion = HistoryDeletion.NONE,
            componentIds = devices.components().map { it.id }.toSet(),
            profileIds = devices.profiles().map { it.id }.toSet(),
        )
    }
}

private fun PlayEventEntity.toExported(title: String?, artist: String?, segments: List<PlaySegmentEntity>) =
    endUtcMs?.let { end ->
        ExportedPlayEvent(
            id, sessionId, entryId, trackId, variantId, sourceId, sourceKind, codec, startUtcMs, timeZone,
            sourceDurationMs, end, playedMs, qualified, title, artist,
            segments.map {
                ExportedPlaySegment(
                    it.id, it.startUtcMs, it.timeZone, it.listenedMs, it.sourceStartMs, it.sourceEndMs,
                    it.speed, it.routeId, it.profileId,
                )
            },
        )
    }

private fun ExportedPlayEvent.toEntity() = PlayEventEntity(
    id, sessionId, entryId, trackId, variantId, sourceId, sourceKind, codec, startUtcMs, timeZone,
    sourceDurationMs, endUtcMs, playedMs, qualified,
)

private fun ExportedPlaySegment.toEntity(eventId: String) = PlaySegmentEntity(
    id, eventId, startUtcMs, timeZone, listenedMs, sourceStartMs, sourceEndMs, speed, routeId, profileId,
)

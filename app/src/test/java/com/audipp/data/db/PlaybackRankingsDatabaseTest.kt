package com.audipp.data.db

import androidx.room.Room
import com.audipp.domain.model.ProviderPolicySnapshot
import com.audipp.domain.model.SourceKind
import com.audipp.domain.usecase.PlaybackRankings
import com.audipp.domain.usecase.RankingDimension
import com.audipp.domain.usecase.RankingMetric
import com.audipp.domain.usecase.RankingPeriod
import com.audipp.domain.usecase.RankingRow
import com.audipp.domain.usecase.RecommendationCandidate
import com.audipp.domain.usecase.RecommendationFactor
import com.audipp.domain.usecase.recommendTracks
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PlaybackRankingsDatabaseTest {
    @Test
    fun mondayAndCalendarBoundariesSplitTimeButKeepTheCountAtTheStart() = runBlocking {
        withDatabase { database ->
            val dao = database.playbackHistoryDao()
            val sunday = event("sunday", "2026-12-06T14:59:59Z")
            val newYear = event("new-year", "2026-12-31T14:59:59Z")
            dao.save(sunday, segment(sunday, 2_000))
            dao.save(newYear, segment(newYear, 2_000))
            val rankings = PlaybackRankings(database)
            suspend fun total(period: RankingPeriod, date: String) = rankings.calculate(
                period, RankingDimension.PERSONAL_TOTAL, RankingMetric.PLAY_COUNT, LocalDate.parse(date),
            ).single()
            assertEquals(RankingRow("total", 1, 1, 1_000), total(RankingPeriod.DAY, "2026-12-06"))
            assertEquals(RankingRow("total", 1, 0, 1_000), total(RankingPeriod.DAY, "2026-12-07"))
            assertEquals(RankingRow("total", 1, 1, 1_000), total(RankingPeriod.WEEK, "2026-12-06"))
            assertEquals(RankingRow("total", 1, 0, 1_000), total(RankingPeriod.WEEK, "2026-12-13"))
            for (period in listOf(RankingPeriod.MONTH, RankingPeriod.YEAR)) {
                assertEquals(RankingRow("total", 1, 2, 3_000), total(period, "2026-12-20"))
                assertEquals(RankingRow("total", 1, 0, 1_000), total(period, "2027-01-01"))
            }
            assertEquals(listOf(RankingRow("total", 1, 2, 4_000)), rankings.allTime(RankingDimension.PERSONAL_TOTAL))
        }
    }

    @Test
    fun ranksOnlyEligibleHistoryAndRecalculatesAfterDeletion() = runBlocking {
        withDatabase { database ->
            val known = event("known")
            val missing = event("missing").copy(trackId = "removed", codec = null, sourceDurationMs = null)
            val provider = event("provider").copy(sourceKind = SourceKind.PROVIDER)
            database.libraryDao().save(LibraryBatch(
                sources = listOf(SourceEntity("source", SourceKind.LOCAL, updatedAt = 0)),
                tracks = listOf(TrackEntity(known.trackId, artistDisplay = "A & B", genre = "Jazz")),
                albums = listOf(AlbumEntity("album")),
                variants = listOf(VariantEntity(known.variantId, known.trackId, "source", "album",
                    codec = "changed-codec", sampleRate = 96_000)),
                artists = listOf(ArtistEntity("a"), ArtistEntity("b")),
                trackArtists = listOf(
                    TrackArtistEntity(known.trackId, "a", "performer", 0),
                    TrackArtistEntity(known.trackId, "b", "performer", 1),
                    TrackArtistEntity(known.trackId, "a", "composer", 0),
                ),
            ))
            val dao = database.playbackHistoryDao()
            val first = segment(known, 1_999).copy(routeId = "usb", profileId = "profile")
            dao.save(known, first)
            dao.save(known, first.copy(id = "route-change", startUtcMs = first.startUtcMs + 1_999, listenedMs = 1,
                sourceStartMs = 1_999, sourceEndMs = 2_000, routeId = "speaker", profileId = null))
            dao.save(known, first.copy(id = "usb-resume", startUtcMs = first.startUtcMs + 2_000, listenedMs = 100,
                sourceStartMs = 2_000, sourceEndMs = 2_100))
            dao.save(missing, segment(missing, 1_000))
            dao.save(provider, segment(provider, 9_000))

            val rankings = PlaybackRankings(database)
            suspend fun knownAndUnknown(dimension: RankingDimension, knownKey: String) {
                assertEquals(
                    listOf(RankingRow(knownKey, 1, 1, 2_100), RankingRow(null, 2, 0, 1_000)),
                    rankings.allTime(dimension),
                )
            }
            knownAndUnknown(RankingDimension.ALBUM, "album")
            knownAndUnknown(RankingDimension.GENRE, "Jazz")
            knownAndUnknown(RankingDimension.CODEC, "flac")
            assertEquals(
                listOf(RankingRow("a", 1, 1, 2_100), RankingRow("b", 1, 1, 2_100), RankingRow(null, 3, 0, 1_000)),
                rankings.allTime(RankingDimension.ARTIST),
            )
            assertEquals(
                listOf(RankingRow("speaker", 1, 1, 1), RankingRow("usb", 1, 1, 2_099), RankingRow(null, 3, 0, 1_000)),
                rankings.allTime(RankingDimension.ROUTE),
            )
            assertEquals(
                listOf(RankingRow(null, 1, 1, 1_001), RankingRow("profile", 1, 1, 2_099)),
                rankings.allTime(RankingDimension.PROFILE),
            )
            for (dimension in listOf(RankingDimension.DEVICE, RankingDimension.SAMPLE_RATE)) {
                assertEquals(listOf(RankingRow(null, 1, 1, 3_100)), rankings.allTime(dimension))
            }
            assertEquals(listOf(RankingRow("total", 1, 1, 3_100)), rankings.allTime(RankingDimension.PERSONAL_TOTAL))

            val candidate = RecommendationCandidate(
                requireNotNull(database.libraryQueryDao().item(known.variantId)),
                SourceEntity("source", SourceKind.LOCAL, updatedAt = 0).toDomain(),
                artistIds = listOf("a", "b"),
            )
            suspend fun recommendations() =
                recommendTracks(dao.rankingEvents(), listOf(candidate), 23, ProviderPolicySnapshot(), 0)
            assertEquals(
                1.0,
                recommendations().tracks.single().reasons.single { it.factor == RecommendationFactor.GENRE }.normalized,
                0.0,
            )

            database.openHelper.writableDatabase.execSQL("DELETE FROM play_events WHERE play_event_id = 'known'")
            assertTrue(dao.segments(known.id).isEmpty())
            assertTrue(recommendations().insufficientHistory)
            assertEquals(listOf(RankingRow("removed", 1, 0, 1_000)), rankings.allTime(RankingDimension.TRACK))
            assertEquals(listOf(RankingRow("total", 1, 0, 1_000)), rankings.allTime(RankingDimension.PERSONAL_TOTAL))
        }
    }

    @Test
    fun artistRankingUsesTheLibraryDisplayNameForScannedRowsWithoutCredits() = runBlocking {
        withDatabase { database ->
            val scanned = event("scanned")
            val alternate = event("alternate").copy(variantId = "alternate")
            val noArtistTag = event("no-artist-tag").copy(variantId = "no-artist-tag")
            val legacy = event("legacy").copy(variantId = "legacy")
            val artistTag = " A & B; C "
            database.libraryDao().save(LibraryBatch(
                sources = listOf(SourceEntity(scanned.sourceId, SourceKind.LOCAL, updatedAt = 0)),
                tracks = listOf(TrackEntity(scanned.trackId, title = "Scanned", artistDisplay = artistTag)),
                variants = listOf(
                    VariantEntity(scanned.variantId, scanned.trackId, scanned.sourceId,
                        localMetadata = VariantLocalMetadata(container = "FLAC", title = "Scanned", artist = artistTag)),
                    VariantEntity(alternate.variantId, scanned.trackId, scanned.sourceId,
                        localMetadata = VariantLocalMetadata(artist = "Alternate artist")),
                    VariantEntity(noArtistTag.variantId, scanned.trackId, scanned.sourceId,
                        localMetadata = VariantLocalMetadata(container = "FLAC", title = "Other variant")),
                    VariantEntity(legacy.variantId, scanned.trackId, scanned.sourceId),
                ),
            ))
            val library = database.libraryQueryDao()
            assertEquals("A & B; C", library.item(scanned.variantId)?.artist)
            assertEquals("Alternate artist", library.item(alternate.variantId)?.artist)
            assertNull(requireNotNull(library.item(noArtistTag.variantId)).artist)
            assertEquals("A & B; C", library.item(legacy.variantId)?.artist)

            val dao = database.playbackHistoryDao()
            for (event in listOf(scanned, alternate, noArtistTag, legacy)) {
                dao.save(event, segment(event, 2_000))
            }
            val rankings = PlaybackRankings(database)
            assertEquals(
                listOf(RankingRow("A & B; C", 1, 2, 4_000), RankingRow(null, 2, 1, 2_000),
                    RankingRow("Alternate artist", 2, 1, 2_000)),
                rankings.allTime(RankingDimension.ARTIST),
            )
            assertEquals(listOf(RankingRow(null, 1, 4, 8_000)), rankings.allTime(RankingDimension.GENRE))
        }
    }

    private suspend fun PlaybackRankings.allTime(dimension: RankingDimension) =
        calculate(RankingPeriod.ALL_TIME, dimension, RankingMetric.PLAY_COUNT)

    private fun event(id: String, start: String = "2026-12-06T14:59:59Z") = PlayEventEntity(
        id, "session", "entry", "track", "variant", "source", SourceKind.LOCAL, "flac",
        Instant.parse(start).toEpochMilli(), "Asia/Tokyo", 4_000,
    )

    private fun segment(event: PlayEventEntity, listenedMs: Long) = PlaySegmentEntity(
        "${event.id}-segment", event.id, event.startUtcMs, event.timeZone, listenedMs, 0, listenedMs,
        1.0, null, null,
    )

    private suspend fun withDatabase(test: suspend (LibraryDatabase) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        try {
            test(database)
        } finally {
            database.close()
        }
    }
}

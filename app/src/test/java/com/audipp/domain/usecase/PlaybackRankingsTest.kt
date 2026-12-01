package com.audipp.domain.usecase

import com.audipp.data.db.PlaySegmentEntity
import com.audipp.data.db.RankingEvent
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRankingsTest {
    @Test
    fun tiesUseCompetitionRankingForEitherMetric() = runBlocking {
        val events = listOf(
            event("c", segment(listenedMs = 300), qualified = false),
            event("b", segment(listenedMs = 50)),
            event("a", segment(listenedMs = 300)),
        )
        assertEquals(
            listOf(RankingRow("a", 1, 1, 300), RankingRow("b", 1, 1, 50), RankingRow("c", 3, 0, 300)),
            rank(events, RankingDimension.TRACK),
        )
        assertEquals(
            listOf(RankingRow("a", 1, 1, 300), RankingRow("c", 1, 0, 300), RankingRow("b", 3, 1, 50)),
            rank(events, RankingDimension.TRACK, RankingMetric.LISTENED_TIME),
        )
    }

    @Test
    fun clockRewindSpeedAndSeeksUseOnlyTheSavedListeningIntervals() = runBlocking {
        val beforeMidnight = segment(listenedMs = 2_000).copy(speed = 2.0, sourceEndMs = 4_000)
        val afterRewind = segment(listenedMs = 1_500, start = "2025-12-31T14:59:58Z").copy(
            id = "rewind", speed = 0.5, sourceStartMs = 300_000, sourceEndMs = 300_750,
        )
        val afterBackwardSeek = segment(listenedMs = 500, start = "2025-12-31T14:59:59.500Z").copy(
            id = "backward-seek", sourceStartMs = 5_000, sourceEndMs = 5_500,
        )
        val events = listOf(event("track", beforeMidnight, afterRewind, afterBackwardSeek))
        val dec31 = LocalDate.of(2025, 12, 31)
        val jan1 = dec31.plusDays(1)
        assertEquals(listOf(RankingRow("total", 1, 1, 3_000)), rank(events, RankingDimension.PERSONAL_TOTAL,
            dates = dec31..dec31))
        assertEquals(listOf(RankingRow("total", 1, 0, 1_000)), rank(events, RankingDimension.PERSONAL_TOTAL,
            dates = jan1..jan1))
        assertEquals(
            listOf(RankingRow("23", 1, 1, 3_000), RankingRow("00", 2, 0, 1_000)),
            rank(events, RankingDimension.HOUR),
        )
        assertEquals(
            listOf(RankingRow("WEDNESDAY", 1, 1, 3_000), RankingRow("THURSDAY", 2, 0, 1_000)),
            rank(events, RankingDimension.WEEKDAY),
        )
    }

    @Test
    fun intervalUsesItsOwnZoneAndSplitsAtOffsetChanges() = runBlocking {
        val segment = segment(start = "2026-04-04T14:45:00Z", listenedMs = 1_800_000)
            .copy(timeZone = "Australia/Lord_Howe")
        val event = event("track", segment).copy(timeZone = "UTC")
        assertEquals(
            listOf(RankingRow("14", 1, 1, 0), RankingRow("01", 2, 0, 1_800_000)),
            rank(listOf(event), RankingDimension.HOUR),
        )
        val apr5 = LocalDate.of(2026, 4, 5)
        assertEquals(listOf(RankingRow("track", 1, 0, 1_800_000)),
            rank(listOf(event), RankingDimension.TRACK, dates = apr5..apr5))
    }

    @Test
    fun missingZoneIsUnknownAndNonPositiveIntervalsDoNotCreateRows() = runBlocking {
        val event = event("track", segment(listenedMs = 10).copy(timeZone = "invalid-zone"),
            segment(listenedMs = 0), segment(listenedMs = -10), qualified = false)
        val day = LocalDate.of(2025, 12, 31)
        assertEquals(listOf(RankingRow(null, 1, 0, 10)), rank(listOf(event), RankingDimension.HOUR))
        assertTrue(rank(listOf(event), RankingDimension.TRACK, dates = day..day).isEmpty())
    }

    @Test
    fun cancelledCalculationPropagatesCancellation() = runBlocking {
        var observedCancellation = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            cancel()
            try {
                rank(listOf(event("track", segment(listenedMs = 10))), RankingDimension.TRACK)
            } catch (failure: CancellationException) {
                observedCancellation = true
                throw failure
            }
        }.join()
        assertTrue(observedCancellation)
    }

    private suspend fun rank(
        events: List<RankingEvent>,
        dimension: RankingDimension,
        metric: RankingMetric = RankingMetric.PLAY_COUNT,
        dates: ClosedRange<LocalDate>? = null,
    ) = rankPlayback(events, dates, dimension, metric)

    private fun event(trackId: String, vararg segments: PlaySegmentEntity, qualified: Boolean = true): RankingEvent {
        val first = segments.first()
        return RankingEvent(
            eventId = trackId, trackId = trackId, albumId = null, artistDisplay = null, genre = null, codec = null,
            startUtcMs = first.startUtcMs, timeZone = first.timeZone, qualified = qualified,
            segments = segments.map { it.copy(eventId = trackId) }, artistIds = emptyList(),
        )
    }

    private fun segment(listenedMs: Long, start: String = "2025-12-31T14:59:59Z") =
        PlaySegmentEntity("segment", "event", Instant.parse(start).toEpochMilli(), "Asia/Tokyo",
            listenedMs, 0, listenedMs, 1.0, null, null)
}

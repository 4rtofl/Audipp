package com.audipp.domain.usecase

import com.audipp.data.db.LibraryDatabase
import com.audipp.data.db.RankingEvent
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class RankingPeriod { DAY, WEEK, MONTH, YEAR, ALL_TIME }

internal enum class RankingDimension {
    TRACK, ALBUM, ARTIST, GENRE, PERSONAL_TOTAL, CODEC, SAMPLE_RATE, HOUR, WEEKDAY, DEVICE, ROUTE, PROFILE,
}

internal enum class RankingMetric { PLAY_COUNT, LISTENED_TIME }

internal data class RankingRow(
    val key: String?,
    val rank: Int,
    val playCount: Long,
    val listenedMs: Long,
)

internal class PlaybackRankings(private val database: LibraryDatabase) {
    suspend fun calculate(
        period: RankingPeriod,
        dimension: RankingDimension,
        metric: RankingMetric,
        date: LocalDate? = null,
    ): List<RankingRow> {
        require((period == RankingPeriod.ALL_TIME) == (date == null))
        val dates = date?.let { anchor ->
            when (period) {
                RankingPeriod.DAY -> anchor..anchor
                RankingPeriod.WEEK -> {
                    val monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    monday..monday.plusDays(6)
                }
                RankingPeriod.MONTH -> anchor.withDayOfMonth(1)..anchor.withDayOfMonth(anchor.lengthOfMonth())
                RankingPeriod.YEAR -> anchor.withDayOfYear(1)..anchor.withDayOfYear(anchor.lengthOfYear())
                RankingPeriod.ALL_TIME -> null
            }
        }
        return withContext(Dispatchers.Default) {
            rankPlayback(database.playbackHistoryDao().rankingEvents(), dates, dimension, metric)
        }
    }
}

private data class RankingTotals(var playCount: Long = 0, var listenedMs: Long = 0)

internal suspend fun rankPlayback(
    events: List<RankingEvent>,
    dates: ClosedRange<LocalDate>?,
    dimension: RankingDimension,
    metric: RankingMetric,
): List<RankingRow> {
    val context = currentCoroutineContext()
    val totals = mutableMapOf<String?, RankingTotals>()
    val byTime = dimension == RankingDimension.HOUR || dimension == RankingDimension.WEEKDAY
    val byRoute = dimension == RankingDimension.ROUTE || dimension == RankingDimension.PROFILE
    for (event in events) {
        context.ensureActive()
        val eventKeys = when (dimension) {
            RankingDimension.TRACK -> listOf(event.trackId)
            RankingDimension.ALBUM -> listOf(event.albumId)
            RankingDimension.ARTIST ->
                rankingArtistKeys(event.artistIds, event.artistDisplay)
            RankingDimension.GENRE -> listOf(event.genre?.takeUnless(String::isBlank))
            RankingDimension.PERSONAL_TOTAL -> listOf("total")
            RankingDimension.CODEC -> listOf(event.codec?.takeUnless(String::isBlank))
            RankingDimension.SAMPLE_RATE, RankingDimension.DEVICE -> listOf(null)
            RankingDimension.HOUR, RankingDimension.WEEKDAY, RankingDimension.ROUTE, RankingDimension.PROFILE ->
                emptyList()
        }
        val countKeys = if (byRoute) mutableSetOf<String?>() else null
        for (segment in event.segments) {
            context.ensureActive()
            if (segment.listenedMs <= 0) continue
            val keys = if (byRoute) {
                val key = if (dimension == RankingDimension.ROUTE) segment.routeId else segment.profileId
                listOf(key?.takeUnless(String::isBlank)).also { countKeys?.addAll(it) }
            } else {
                eventKeys
            }
            val zone = if (dates != null || byTime) historyZone(segment.timeZone) else null
            var utcMs = segment.startUtcMs
            var remainingMs = segment.listenedMs
            while (remainingMs > 0) {
                context.ensureActive()
                val local = zone?.let { Instant.ofEpochMilli(utcMs).atZone(it) }
                val sliceMs = if (local == null) remainingMs else minOf(remainingMs, millisToBoundary(local, dimension))
                if (dates == null || (local != null && local.toLocalDate() in dates)) {
                    val sliceKeys = if (byTime) listOf(timeKey(local, dimension)) else keys
                    for (key in sliceKeys) totals.getOrPut(key, ::RankingTotals).listenedMs += sliceMs
                }
                remainingMs -= sliceMs
                utcMs += sliceMs
            }
        }
        if (event.qualified) {
            val start = if (dates != null || byTime) {
                event.localStart()
            } else {
                null
            }
            if (dates == null || (start != null && start.toLocalDate() in dates)) {
                val keys = when {
                    byTime -> listOf(timeKey(start, dimension))
                    countKeys != null -> countKeys
                    else -> eventKeys
                }
                for (key in keys) totals.getOrPut(key, ::RankingTotals).playCount++
            }
        }
    }
    fun score(row: RankingTotals): Long =
        if (metric == RankingMetric.PLAY_COUNT) row.playCount else row.listenedMs

    var previousScore: Long? = null
    var rank = 0
    return totals.entries
        .sortedWith(compareByDescending<Map.Entry<String?, RankingTotals>> { score(it.value) }.thenBy { it.key })
        .mapIndexed { index, (key, row) ->
            context.ensureActive()
            val score = score(row)
            if (score != previousScore) rank = index + 1
            previousScore = score
            RankingRow(key, rank, row.playCount, row.listenedMs)
        }
}

internal fun rankingArtistKeys(artistIds: List<String>, artistDisplay: String?): List<String?> =
    if (artistIds.isEmpty()) listOf(artistDisplay) else artistIds.distinct()

internal fun RankingEvent.localStart(): ZonedDateTime? =
    historyZone(timeZone)?.let { Instant.ofEpochMilli(startUtcMs).atZone(it) }

private fun historyZone(id: String): ZoneId? = try {
    ZoneId.of(id)
} catch (_: DateTimeException) {
    null
}

private fun timeKey(local: ZonedDateTime?, dimension: RankingDimension): String? =
    if (dimension == RankingDimension.HOUR) local?.hour?.toString()?.padStart(2, '0')
    else local?.dayOfWeek?.name

private fun millisToBoundary(local: ZonedDateTime, dimension: RankingDimension): Long {
    val instant = local.toInstant()
    val nextBoundary = if (dimension == RankingDimension.HOUR) {
        local.toLocalDateTime().truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant(local.offset)
    } else {
        local.toLocalDate().plusDays(1).atStartOfDay(local.zone).toInstant()
    }
    // An offset change can move local time into a different hour or back across midnight.
    val transition = local.zone.rules.nextTransition(instant)?.instant
    val boundary = if (transition != null && transition < nextBoundary) transition else nextBoundary
    return boundary.toEpochMilli() - instant.toEpochMilli()
}

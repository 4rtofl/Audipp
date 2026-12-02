package com.audipp.domain.usecase

import com.audipp.data.db.LibraryItem
import com.audipp.data.db.RankingEvent
import com.audipp.domain.model.Availability
import com.audipp.domain.model.PermissionState
import com.audipp.domain.model.ProviderPolicySnapshot
import com.audipp.domain.model.ProviderScope
import com.audipp.domain.model.ProviderUse
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.SourceRef
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RecommendationCandidate(
    val item: LibraryItem,
    val source: SourceRef,
    val artistIds: List<String> = emptyList(),
    val providerScope: ProviderScope? = null,
)

internal enum class RecommendationFactor(val weight: Int) {
    ARTIST(40), GENRE(35), HOUR(20), METADATA(5),
}

internal data class RecommendationReason(
    val factor: RecommendationFactor,
    val normalized: Double,
    val contribution: Double,
)

internal data class RecommendedTrack(
    val item: LibraryItem,
    val score: Double,
    val reasons: List<RecommendationReason>,
)

internal data class RecommendationResult(
    val tracks: List<RecommendedTrack>,
    val insufficientHistory: Boolean,
) {
    val version: Int get() = 1
}

/** History comes from the caller's current, consented rankingEvents snapshot. */
internal suspend fun recommendTracks(
    history: List<RankingEvent>,
    candidates: List<RecommendationCandidate>,
    selectedHour: Int?,
    policies: ProviderPolicySnapshot,
    nowEpochMs: Long,
): RecommendationResult {
    require(selectedHour == null || selectedHour in 0..23)
    val context = currentCoroutineContext()
    val artistCounts = mutableMapOf<String, Long>()
    val genreCounts = mutableMapOf<String, Long>()
    val hourCounts = mutableMapOf<String, Long>()
    var totalPlays = 0L
    var hourPlays = 0L
    val countedEvents = mutableSetOf<String>()
    for (event in history) {
        context.ensureActive()
        if (!event.qualified || !countedEvents.add(event.eventId)) continue
        totalPlays++
        for (artist in rankingArtistKeys(event.artistIds, event.artistDisplay).filterNotNull()) {
            if (artist.isNotBlank()) artistCounts.merge(artist, 1, Long::plus)
        }
        event.genre.recommendationGenreKey()?.let { genreCounts.merge(it, 1, Long::plus) }
        if (selectedHour != null && event.localStart()?.hour == selectedHour) {
            hourPlays++
            hourCounts.merge(event.trackId, 1, Long::plus)
        }
    }
    if (artistCounts.isEmpty() && genreCounts.isEmpty() && hourPlays == 0L) {
        return RecommendationResult(emptyList(), insufficientHistory = true)
    }

    val tracks = candidates.mapNotNull { candidate ->
        context.ensureActive()
        val source = candidate.source
        if (source.availability != Availability.PLAYABLE && source.availability != Availability.UNKNOWN) {
            return@mapNotNull null
        }
        if (source.kind == SourceKind.PROVIDER) {
            val scope = candidate.providerScope
            if (scope == null || scope.providerKey != source.providerKey ||
                policies.permission(scope, ProviderUse.RECOMMENDATION).currentState(nowEpochMs) !=
                    PermissionState.ALLOWED
            ) return@mapNotNull null
        }
        val item = candidate.item
        val factors = buildList {
            val artists = rankingArtistKeys(candidate.artistIds, item.artist).filterNotNull()
                .filterNot(String::isBlank)
            if (artistCounts.isNotEmpty() && artists.isNotEmpty()) {
                val count = artists.maxOf { artistCounts[it] ?: 0 }
                add(RecommendationFactor.ARTIST to count.toDouble() / totalPlays)
            }
            val genre = item.genre.recommendationGenreKey()
            if (genreCounts.isNotEmpty() && genre != null) {
                add(RecommendationFactor.GENRE to (genreCounts[genre] ?: 0).toDouble() / totalPlays)
            }
            if (hourPlays > 0) {
                add(RecommendationFactor.HOUR to (hourCounts[item.trackId] ?: 0).toDouble() / hourPlays)
            }
        }
        if (factors.isEmpty()) return@mapNotNull null
        val filledFields = listOf(item.title, item.artist, item.album, item.genre).count { !it.isNullOrBlank() } +
            if (item.year == null) 0 else 1
        val allFactors = factors + (RecommendationFactor.METADATA to filledFields / 5.0)
        val weightSum = allFactors.sumOf { it.first.weight }
        val reasons = allFactors.map { (factor, normalized) ->
            RecommendationReason(factor, normalized, normalized * factor.weight / weightSum)
        }
        RecommendedTrack(item, reasons.sumOf { it.contribution }.coerceAtMost(1.0), reasons)
    }.sortedWith(
        compareByDescending<RecommendedTrack> { it.score }.thenBy { it.item.trackId }.thenBy { it.item.variantId },
    ).distinctBy { it.item.trackId }.take(50)

    return RecommendationResult(tracks, insufficientHistory = false)
}

private fun String?.recommendationGenreKey(): String? =
    this?.trim()?.takeIf(String::isNotEmpty)?.lowercase()

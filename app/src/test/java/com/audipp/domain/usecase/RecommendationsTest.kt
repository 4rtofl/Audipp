package com.audipp.domain.usecase

import com.audipp.data.db.LibraryItem
import com.audipp.data.db.RankingEvent
import com.audipp.domain.model.Availability
import com.audipp.domain.model.PermissionState
import com.audipp.domain.model.ProviderPermissionEvidence
import com.audipp.domain.model.ProviderPolicy
import com.audipp.domain.model.ProviderPolicySnapshot
import com.audipp.domain.model.ProviderScope
import com.audipp.domain.model.ProviderUse
import com.audipp.domain.model.SourceId
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.SourceRef
import com.audipp.domain.model.UsePermission
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationsTest {
    @Test
    fun qualifiedPlaysAndLocalStartHourDetermineTheFourContributions() = runBlocking {
        val first = event("1").copy(artistIds = listOf("a", "a", "b"))
        val result = recommendTracks(
            listOf(
                first, first, event("2").copy(trackId = "other"),
                event("3").copy(trackId = "third", timeZone = "UTC", artistDisplay = "Other", genre = "Rock"),
                event("4").copy(qualified = false),
            ),
            listOf(candidate("track").copy(artistIds = listOf("a", "b"))),
            selectedHour = 9,
            ProviderPolicySnapshot(),
            nowEpochMs = 100,
        )
        val track = result.tracks.single()
        assertEquals(1, result.version)
        assertEquals(RecommendationFactor.entries, track.reasons.map { it.factor })
        val expected = listOf(1.0 / 3, 2.0 / 3, 0.5, 1.0)
        val weights = listOf(0.40, 0.35, 0.20, 0.05)
        track.reasons.forEachIndexed { index, reason ->
            assertEquals(expected[index], reason.normalized, 1e-12)
            assertEquals(expected[index] * weights[index], reason.contribution, 1e-12)
        }
        assertEquals(expected.zip(weights).sumOf { (value, weight) -> value * weight }, track.score, 1e-12)
    }

    @Test
    fun missingTasteIsRemovedFromWeightSumButKnownZeroIsKept() = runBlocking {
        val base = candidate("track")
        val result = recommendTracks(
            listOf(event("1")),
            listOf(base.copy(item = base.item.copy(artist = "Unheard", genre = " ", year = null))),
            null, ProviderPolicySnapshot(), 100,
        )
        val track = result.tracks.single()
        assertEquals(
            listOf(
                RecommendationReason(RecommendationFactor.ARTIST, 0.0, 0.0),
                RecommendationReason(RecommendationFactor.METADATA, 0.6, 3.0 / 45),
            ),
            track.reasons,
        )
        assertEquals(3.0 / 45, track.score, 1e-12)
    }

    @Test
    fun genreMatchesAcrossWhitespaceAndCaseOnBothSides() = runBlocking {
        val base = candidate("track")
        val result = recommendTracks(
            listOf(event("1").copy(genre = "Jazz "), event("2").copy(genre = "jazz")),
            listOf(base.copy(item = base.item.copy(genre = " JAZZ "))),
            null, ProviderPolicySnapshot(), 100,
        )
        val reason = result.tracks.single().reasons.single { it.factor == RecommendationFactor.GENRE }
        assertEquals(1.0, reason.normalized, 1e-12)
        assertEquals(35.0 / 80, reason.contribution, 1e-12)
    }

    @Test
    fun insufficientHistoryDependsOnlyOnUsableHistoryFactors() = runBlocking {
        val base = candidate("track")
        val metadataOnly = base.copy(item = base.item.copy(artist = null, genre = null))
        val history = listOf(event("1"))
        val blankHistory = listOf(event("1").copy(artistDisplay = null, genre = " \t "))
        for (insufficient in listOf(emptyList(), blankHistory)) {
            val result = recommendTracks(insufficient, listOf(base), null, ProviderPolicySnapshot(), 100)
            assertTrue(result.insufficientHistory)
            assertTrue(result.tracks.isEmpty())
        }
        for (candidates in listOf(emptyList(), listOf(metadataOnly))) {
            val result = recommendTracks(history, candidates, null, ProviderPolicySnapshot(), 100)
            assertFalse(result.insufficientHistory)
            assertTrue(result.tracks.isEmpty())
        }
    }

    @Test
    fun tiesUseTrackThenVariantIdAndLimitToFiftyTracks() = runBlocking {
        val duplicate = candidate("00").let { it.copy(item = it.item.copy(variantId = "alternate")) }
        val candidates = (0..55).map { candidate(it.toString().padStart(2, '0')) } + duplicate
        suspend fun score(input: List<RecommendationCandidate>) =
            recommendTracks(listOf(event("1")), input, null, ProviderPolicySnapshot(), 100)
        val result = score(candidates.reversed())
        assertEquals(result, score(candidates))
        assertEquals((0..49).map { it.toString().padStart(2, '0') }, result.tracks.map { it.item.trackId })
        assertEquals("alternate", result.tracks.first().item.variantId)
        assertTrue(result.tracks.all { it.score == 1.0 })
    }

    @Test
    fun onlyCurrentlyPermittedProviderScopeAndUsableSourcesCanEnterResults() = runBlocking {
        val allowed = ProviderScope("test", "account", "app", "region", "current")
        val denied = allowed.copy(contractId = "denied")
        val expired = allowed.copy(contractId = "expired")
        val grant = UsePermission(PermissionState.ALLOWED, ProviderPermissionEvidence("ref", "ref", 10, 101))
        val policies = ProviderPolicySnapshot(policies = listOf(
            ProviderPolicy(allowed, mapOf(ProviderUse.RECOMMENDATION to grant)),
            ProviderPolicy(denied, mapOf(
                ProviderUse.RECOMMENDATION to UsePermission(PermissionState.DENIED),
                ProviderUse.SEARCH to grant,
            )),
            ProviderPolicy(expired, mapOf(
                ProviderUse.RECOMMENDATION to grant.copy(evidence = grant.evidence?.copy(expiresAtEpochMs = 100)),
            )),
        ))
        fun provider(id: String, scope: ProviderScope?) = candidate(id).copy(
            source = SourceRef(SourceId(id), SourceKind.PROVIDER, "test", id, availability = Availability.PLAYABLE),
            providerScope = scope,
        )
        val missing = candidate("missing").let { it.copy(source = it.source.copy(availability = Availability.MISSING)) }
        val result = recommendTracks(
            listOf(event("1")),
            listOf(
                provider("allowed", allowed), provider("denied", denied), provider("expired", expired),
                provider("unknown", null), provider("wrong-provider", allowed.copy(providerKey = "other")), missing,
            ),
            null, policies, 100,
        )
        assertEquals(listOf("allowed"), result.tracks.map { it.item.trackId })
    }

    private fun event(id: String) = RankingEvent(
        id, "track", null, "Artist", "Jazz", null, 0, "Asia/Tokyo", true, emptyList(), emptyList(),
    )

    private fun candidate(id: String) = RecommendationCandidate(
        LibraryItem("variant-$id", id, null, "Title", "Album", "Artist", "Jazz", 2000, null),
        SourceRef(SourceId(id), SourceKind.LOCAL, availability = Availability.PLAYABLE),
    )
}

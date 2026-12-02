package com.audipp.domain.export

import com.audipp.domain.device.RegistryOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPlannerTest {
    private val document = sampleDocument()
    private val local = emptyLocal().copy(variantIds = setOf("variant-a", "variant-b"))

    @Test
    fun everythingNewIsPlannedAndNothingIsSkipped() {
        val plan = planImport(document, local)
        assertEquals(document.settings, plan.settings)
        assertEquals(document.playlists, plan.playlists)
        assertEquals(document.history.events, plan.historyEvents)
        assertEquals(ImportSkipped(evidenceNeedsReassessment = 1, convolutionDisabled = 1), plan.skipped)
    }

    @Test
    fun anImportedFileAppliedAgainAddsNothing() {
        val plan = planImport(document, local)
        val after = local.copy(
            playlistIds = plan.playlists.map { it.id }.toSet(),
            playlistNames = plan.playlists.map { it.name }.toSet(),
            playlistEntryIds = plan.playlists.flatMap { p -> p.entries.map { it.entryId } }.toSet(),
            historyEventIds = plan.historyEvents.map { it.id }.toSet(),
            componentIds = plan.components.map { it.id }.toSet(),
            profileIds = plan.profiles.map { it.id }.toSet(),
        )
        val again = planImport(document, after)
        assertTrue(again.playlists.isEmpty() && again.historyEvents.isEmpty())
        assertTrue(again.components.isEmpty() && again.profiles.isEmpty())
        assertEquals(2, again.skipped.playlistsExisting)
        assertEquals(2, again.skipped.historyDuplicate)
        assertEquals(1, again.skipped.profilesExisting)
        assertEquals(1, again.skipped.componentsExisting)
    }

    @Test
    fun playlistsKeepTheLocalCopyOnIdOrNameCollision() {
        val plan = planImport(
            document,
            local.copy(playlistIds = setOf("playlist-1"), playlistNames = setOf("Night")),
        )
        assertTrue(plan.playlists.isEmpty())
        assertEquals(1, plan.skipped.playlistsExisting)
        assertEquals(1, plan.skipped.playlistsNameConflict)
    }

    @Test
    fun entriesWithoutALocalTrackOrWithATakenEntryIdAreDroppedNotGuessed() {
        val plan = planImport(
            document,
            local.copy(variantIds = setOf("variant-a"), playlistEntryIds = setOf("entry-3")),
        )
        val morning = plan.playlists.single { it.id == "playlist-1" }
        assertEquals(listOf("entry-1"), morning.entries.map { it.entryId })
        assertTrue(plan.playlists.single { it.id == "playlist-2" }.entries.isEmpty())
        assertEquals(1, plan.skipped.playlistEntriesUnresolved)
        assertEquals(1, plan.skipped.playlistEntriesConflict)
    }

    @Test
    fun deletedHistoryIsNotRestoredAndDuplicatesAreCountedSeparately() {
        val plan = planImport(
            document,
            local.copy(
                historyEventIds = setOf("event-1"),
                historyDeletion = HistoryDeletion(0, setOf("event-2")),
            ),
        )
        assertTrue(plan.historyEvents.isEmpty())
        assertEquals(1, plan.skipped.historyDuplicate)
        assertEquals(1, plan.skipped.historyDeleted)
    }

    @Test
    fun aFileFromAnOlderDeletionGenerationBringsNoHistoryBack() {
        val deleted = local.copy(historyDeletion = HistoryDeletion(2, emptySet()))
        val old = planImport(document.copy(history = document.history.copy(deletionGeneration = 1)), deleted)
        assertTrue(old.historyEvents.isEmpty())
        assertEquals(2, old.skipped.historyStaleGeneration)
        // 同じ世代以降なら、削除記録にない履歴だけが戻る。
        val current = planImport(document.copy(history = document.history.copy(deletionGeneration = 2)), deleted)
        assertEquals(2, current.historyEvents.size)
        assertEquals(0, current.skipped.historyStaleGeneration)
        // 履歴以外は世代に影響されない。
        assertEquals(2, old.playlists.size)
    }

    @Test
    fun capabilitiesFromAnotherDeviceAreReassessedNotTrusted() {
        val plan = planImport(document, local)
        val component = plan.components.single()
        assertEquals(listOf(RegistryOrigin.MANUFACTURER), component.evidence.map { it.origin })
        assertEquals(1, plan.skipped.evidenceNeedsReassessment)
        val preset = plan.profiles.single().presets.single()
        assertEquals(false, preset.settings.dsp?.convolutionEnabled)
        assertEquals(document.deviceProfiles.profiles.single().presets.single().safeVolume, preset.safeVolume)
        assertEquals(1, plan.skipped.convolutionDisabled)
    }

    @Test
    fun localComponentsAndProfilesAreNeverOverwritten() {
        val plan = planImport(document, local.copy(componentIds = setOf("component-1")))
        assertTrue(plan.components.isEmpty())
        assertEquals("profile-1", plan.profiles.single().id)
        assertEquals(1, plan.skipped.componentsExisting)
        assertEquals(0, plan.skipped.evidenceNeedsReassessment)
        assertNull(planImport(document, local.copy(profileIds = setOf("profile-1"))).profiles.firstOrNull())
        assertFalse(planImport(document, local).profiles.isEmpty())
    }
}

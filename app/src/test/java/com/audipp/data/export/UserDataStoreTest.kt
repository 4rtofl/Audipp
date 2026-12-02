package com.audipp.data.export

import android.database.sqlite.SQLiteConstraintException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.audipp.data.db.PlayEventEntity
import com.audipp.data.db.PlaylistEntity
import com.audipp.data.db.PlaylistItemEntity
import com.audipp.data.preferences.PreferenceOperation
import com.audipp.data.preferences.PreferenceStorageException
import com.audipp.data.preferences.PreferenceStore
import com.audipp.domain.device.RegistryOrigin
import com.audipp.domain.export.HistoryDeletion
import com.audipp.domain.export.LocalUserData
import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.UserDataDecoding
import com.audipp.domain.export.UserDataDocument
import com.audipp.domain.export.encodeUserData
import com.audipp.domain.export.planImport
import com.audipp.domain.model.ThemeMode
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class UserDataStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val devices = UserDataDevices(context, scope) { temporary.newFolder() }

    @After
    fun tearDown() {
        devices.close()
        scope.cancel()
    }

    private fun newDevice() = devices.newDevice()

    private fun roundTrip(document: UserDataDocument): UserDataDocument =
        (UserDataCodec.decode(encodeUserData(document).toByteArray()) as UserDataDecoding.Accepted).document

    @Test
    fun theExportShowsWhatItContainsAndLeavesOutProviderHistoryAndLocalReferences() = runBlocking {
        val source = newDevice().apply { seedUserData() }
        val bundle = source.store().collect()
        val document = bundle.document

        assertEquals(ThemeMode.LIGHT, document.settings.theme)
        assertEquals(listOf("Mix"), document.playlists.map { it.name })
        assertEquals(listOf("Song"), document.playlists.single().entries.map { it.title }.distinct())
        assertEquals(listOf("local"), document.history.events.map { it.id })
        assertEquals(listOf("entry-a", "entry-b"), document.playlists.single().entries.map { it.entryId })
        assertEquals("Band", document.history.events.single().artist)
        assertEquals(listOf("segment"), document.history.events.single().segments.map { it.id })
        assertEquals(2, bundle.excludedProviderItems)
        assertEquals(3, bundle.excludedHistoryEvents)
        assertEquals(1, bundle.excludedImpulseResponses)
        assertEquals(77, document.exportedAtUtcMs)
        assertEquals(1, document.deviceProfiles.profiles.size)
        val text = encodeUserData(document)
        assertFalse(text.contains("content://"))
        assertFalse(text.contains("provider-segment"))
        assertFalse(text.contains("Provider Song"))
        // 再生中・壁時計の巻き戻り・未知のタイムゾーンがあっても、書き出したファイルは丸ごと拒否されない。
        assertEquals(UserDataDecoding.Accepted(document), UserDataCodec.decode(text.toByteArray()))
    }

    @Test
    fun aRestoreOnAnotherInstallAddsOnlyWhatItCanTrustAndAReimportAddsNothing() = runBlocking {
        val source = newDevice().apply { seedUserData() }
        val document = roundTrip(source.store().collect().document)

        val target = newDevice().apply { seedLibrary() }
        val applied = target.store().apply(document)

        assertEquals(1, applied.playlists.size)
        assertEquals(1, applied.historyEvents.size)
        val restored = target.store().collect().document
        assertEquals(document.playlists, restored.playlists)
        assertEquals(document.history.events, restored.history.events)
        assertEquals(document.settings, restored.settings)
        val component = restored.deviceProfiles.components.single()
        assertEquals(listOf(RegistryOrigin.MANUFACTURER), component.evidence.map { it.origin })
        assertEquals(false, restored.deviceProfiles.profiles.single().presets.single().settings.dsp?.convolutionEnabled)

        val again = target.store().apply(document)
        assertTrue(again.playlists.isEmpty() && again.historyEvents.isEmpty())
        assertTrue(again.components.isEmpty() && again.profiles.isEmpty())
        assertEquals(restored, target.store().collect().document)
    }

    @Test
    fun playlistsWithoutTheirTracksOnThisInstallAreNotGuessed() = runBlocking {
        val document = roundTrip(newDevice().apply { seedUserData() }.store().collect().document)
        val empty = newDevice()
        val plan = empty.store().apply(document)
        assertEquals(2, plan.skipped.playlistEntriesUnresolved)
        assertTrue(empty.store().collect().document.playlists.single().entries.isEmpty())
    }

    @Test
    fun aFailedLibraryWriteLeavesNoPartialPlaylistOrHistory() = runBlocking {
        val target = newDevice().apply { seedLibrary() }
        val document = roundTrip(newDevice().apply { seedUserData() }.store().collect().document)
        val plan = planImport(
            document,
            LocalUserData(
                emptySet(), emptySet(), emptySet(), setOf("variant-a", "variant-b"), emptySet(),
                HistoryDeletion.NONE, emptySet(), emptySet(),
            ),
        )
        val dao = target.library.userDataDao()
        val playlist = plan.playlists.single()
        val event = plan.historyEvents.single()
        val entities = listOf(PlaylistEntity(playlist.id, playlist.name, 1, 2, 0))
        val items = playlist.entries.mapIndexed { index, entry ->
            PlaylistItemEntity(entry.entryId, playlist.id, index, entry.variantId)
        }
        val entity = PlayEventEntity(
            event.id, event.sessionId, event.entryId, event.trackId, event.variantId, event.sourceId,
            event.sourceKind, event.codec, event.startUtcMs, event.timeZone, event.sourceDurationMs,
        )
        // 同じ履歴 ID を 2 つ渡して 2 つ目の挿入を失敗させる。
        try {
            dao.insertAll(entities, items, listOf(entity, entity), emptyList())
            fail("The duplicated event id must fail")
        } catch (_: SQLiteConstraintException) {
            assertTrue(target.store().collect().document.playlists.isEmpty())
            assertTrue(target.store().collect().document.history.events.isEmpty())
        }
    }

    private class FailingWrites(private val raw: DataStore<Preferences>) : DataStore<Preferences> {
        var failing = true
        override val data = raw.data
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failing) throw IOException("disk full")
            return raw.updateData(transform)
        }
    }

    @Test
    fun anInterruptedImportKeepsWhatWasWrittenAndIsCompletedByImportingTheSameFileAgain() = runBlocking {
        val document = roundTrip(newDevice().apply { seedUserData() }.store().collect().document)
        val base = newDevice().apply { seedLibrary() }
        val settings = FailingWrites(
            PreferenceDataStoreFactory.create(scope = scope) { File(temporary.newFolder(), "settings.preferences_pb") },
        )
        val target = UserDataDevice(base.library, base.devices, PreferenceStore(settings))

        // 設定は最後に書くため、ここで失敗しても、先に確定した保管先は残る。
        try {
            target.store().apply(document)
            fail("The settings write must fail")
        } catch (error: PreferenceStorageException) {
            assertEquals(PreferenceOperation.WRITE, error.operation)
        }
        settings.failing = false
        val partial = target.store().collect().document
        assertEquals(1, partial.playlists.size)
        assertEquals(1, partial.history.events.size)
        assertEquals(1, partial.deviceProfiles.profiles.size)
        assertEquals(ThemeMode.SYSTEM, partial.settings.theme)

        val plan = target.store().apply(document)
        assertTrue(plan.playlists.isEmpty() && plan.historyEvents.isEmpty() && plan.profiles.isEmpty())
        val restored = target.store().collect().document
        assertEquals(ThemeMode.LIGHT, restored.settings.theme)
        assertEquals(partial.copy(settings = restored.settings), restored)
    }
}

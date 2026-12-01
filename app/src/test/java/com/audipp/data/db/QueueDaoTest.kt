package com.audipp.data.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import com.audipp.domain.model.Availability
import com.audipp.domain.model.QueueEntry
import com.audipp.domain.model.QueueEntryId
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.VariantId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class QueueDaoTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: LibraryDatabase
    private val dao get() = db.queueDao()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun swapsReversalAndMixedEditsKeepTheCurrentEntryAndDuplicateMissingVariants() = runBlocking {
        val a = entry("a")
        val b = entry("b")
        val c = entry("c")
        val d = entry("d")
        prepareQueue(listOf(a, b, c), current = b)
        db.libraryDao().markSourceMissing("source", 2)

        assertUpdated(1, listOf(b, a, c))
        assertUpdated(2, listOf(c, a, b))
        assertUpdated(3, listOf(d, b, a))

        assertEquals(checkpoint(b).copy(queueRevision = 4), dao.checkpoint())
        assertEquals(Availability.MISSING, db.libraryDao().trackVariant(b.variantId)?.source?.availability)
        assertFalse(dao.saveCheckpoint(checkpoint(c).copy(queueRevision = 4)))
        assertEquals(QueueEditResult.StaleRevision, dao.replaceEntries("queue", 3, emptyList(), 5))
    }

    @Test
    fun failedInsertRollsBackOrderRevisionAndCheckpoint() = runBlocking {
        val a = entry("a")
        val b = entry("b")
        prepareQueue(listOf(a, b), current = a)
        val before = dao.read("queue")

        try {
            dao.replaceEntries("queue", 1, listOf(b, entry("unknown", "missing-variant")), 2, a.entryId)
            fail("The new entry must reference an existing variant")
        } catch (_: SQLiteConstraintException) {
            assertEquals(before, dao.read("queue"))
            assertEquals(checkpoint(a), dao.checkpoint())
        }
    }

    @Test
    fun repeatedUnplayableLibrarySelectionsKeepOnlyTheResumeQueueAndLatestSelection() = runBlocking {
        val manual = entry("manual")
        prepareQueue(listOf(manual), current = manual)
        val resume = entry("resume")
        dao.createLibraryQueue("library-resume", listOf(resume), 1)
        val saved = PlaybackCheckpointEntity("library-resume", 0, resume.entryId.value, 500, 2)
        assertTrue(dao.saveCheckpoint(saved))
        val playlists = db.playlistDao()
        val playlistId = "library-playlist"
        val playlistEntries = listOf(PlaylistEntry("playlist-entry", resume.variantId))
        assertEquals(PlaylistEditResult.UPDATED, playlists.create(playlistId, "Saved songs", 2))
        assertEquals(PlaylistEditResult.UPDATED, playlists.replaceEntries(playlistId, 0, playlistEntries, 2))
        db.libraryDao().markSourceMissing("source", 3)

        repeat(3) { index ->
            val selection = entry("selection-$index")
            val queueId = "library-selection-$index"
            dao.createLibraryQueue(queueId, listOf(selection), index + 4L)

            for (earlier in 0 until index) {
                assertNull(dao.read("library-selection-$earlier"))
            }
            assertEquals(listOf(selection), dao.read(queueId)?.entries)
            assertEquals(selection.variantId.value, dao.entryVariantId(queueId, selection.entryId.value, 0))
            assertNull(dao.entryVariantId(queueId, selection.entryId.value, 1))
            assertEquals(listOf(resume), dao.read(saved.queueId)?.entries)
            assertEquals(saved, dao.checkpoint())
        }
        assertEquals(listOf(manual), dao.read("queue")?.entries)
        assertEquals(playlistEntries, playlists.read(playlistId)?.entries)
    }

    @Test
    fun failedLibraryQueueSaveRollsBackDeletionOfThePreviousSelection() = runBlocking {
        val manual = entry("manual")
        prepareQueue(listOf(manual), current = manual)
        val previous = entry("selection")
        dao.createLibraryQueue("library-selection", listOf(previous), 2)
        try {
            dao.createLibraryQueue("library-failed", listOf(entry("bad", "missing-variant")), 3)
            fail("Creating the queue must roll back if an item cannot be inserted")
        } catch (_: SQLiteConstraintException) {
            assertNull(dao.read("library-failed"))
        }
        assertEquals(listOf(previous), dao.read("library-selection")?.entries)
        assertEquals(checkpoint(manual), dao.checkpoint())
    }

    @Test
    fun clearRequiresStopForTheCurrentEntryAndRejectsLateCheckpoint() = runBlocking {
        val a = entry("a")
        val b = entry("b")
        prepareQueue(listOf(a, b), current = a)

        assertEquals(QueueEditResult.StopRequired(a.entryId), dao.replaceEntries("queue", 1, emptyList(), 2))
        assertEquals(listOf(a, b), dao.read("queue")?.entries)
        assertTrue(dao.saveCheckpoint(checkpoint(b)))
        assertEquals(
            QueueEditResult.StopRequired(b.entryId),
            dao.replaceEntries("queue", 1, emptyList(), 2, a.entryId),
        )
        assertUpdated(1, emptyList(), b.entryId)

        assertEquals(checkpoint(b).copy(queueRevision = 2, entryId = null, positionMs = null), dao.checkpoint())
        assertFalse(dao.saveCheckpoint(checkpoint(b)))
    }

    @Test
    fun removingTheStoppedLiveEntryClearsAnOlderCheckpointForARetainedEntry() = runBlocking {
        val a = entry("a")
        val b = entry("b")
        prepareQueue(listOf(a, b), current = a)

        assertUpdated(1, listOf(a), b.entryId)

        assertEquals(checkpoint(a).copy(queueRevision = 2, entryId = null, positionMs = null), dao.checkpoint())
    }

    @Test
    fun migratesTheExportedV1SchemaWithoutDroppingLibraryRows() = runBlocking {
        val name = "queue-migration.db"
        context.createLibraryDatabaseFromSchema(name, version = 1) { old ->
            old.execSQL("INSERT INTO tracks (track_id, title) VALUES ('song', 'Before migration')")
        }
        val upgraded = LibraryDatabase.open(context, name)
        try {
            assertEquals("Before migration", upgraded.libraryDao().track("song")?.title)
            upgraded.queueDao().create("queue", null, 1)
            assertEquals(emptyList<QueueEntry>(), upgraded.queueDao().read("queue")?.entries)
            assertNull(upgraded.queueDao().checkpoint())
        } finally {
            upgraded.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun prepareQueue(entries: List<QueueEntry>, current: QueueEntry) {
        db.libraryDao().save(
            LibraryBatch(
                sources = listOf(SourceEntity("source", SourceKind.LOCAL, updatedAt = 1)),
                tracks = listOf(TrackEntity("track")),
                variants = listOf(VariantEntity("variant", "track", "source")),
            ),
        )
        dao.create("queue", null, 1)
        assertUpdated(0, entries)
        assertTrue(dao.saveCheckpoint(checkpoint(current)))
    }

    private suspend fun assertUpdated(revision: Long, entries: List<QueueEntry>, stopped: QueueEntryId? = null) {
        assertEquals(
            QueueEditResult.Updated(revision + 1),
            dao.replaceEntries("queue", revision, entries, revision + 1, stopped),
        )
        assertEquals(entries, dao.read("queue")?.entries)
        assertEquals(revision + 1, dao.read("queue")?.queue?.revision)
    }

    private fun entry(id: String, variant: String = "variant") = QueueEntry(QueueEntryId(id), VariantId(variant))

    private fun checkpoint(current: QueueEntry) =
        PlaybackCheckpointEntity("queue", 1, current.entryId.value, 12_000, 2)
}

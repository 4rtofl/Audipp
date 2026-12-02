package com.audipp.ui.settings

import com.audipp.data.export.UserDataDevices
import com.audipp.domain.export.ImportRejection
import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.encodeUserData
import com.audipp.domain.model.ThemeMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class DataTransferControllerTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val devices = UserDataDevices(RuntimeEnvironment.getApplication(), scope) { temporary.newFolder() }

    @After
    fun tearDown() {
        devices.close()
        scope.cancel()
    }

    @Test(timeout = 20000)
    fun exportShowsTheContentsFirstThenWritesExactlyThat() = runBlocking {
        val source = devices.newDevice().apply { seedUserData() }
        val controller = DataTransferController(source.store())
        controller.prepareExport()
        val ready = controller.state.value as DataTransferState.ExportReady
        assertEquals(1, ready.bundle.document.playlists.size)
        assertEquals(2, ready.bundle.excludedProviderItems)

        val output = ByteArrayOutputStream()
        controller.export({ output }, { error("Nothing to delete") })
        assertEquals(DataTransferState.Exported, controller.state.value)
        val text = output.toString(Charsets.UTF_8)
        assertEquals(encodeUserData(ready.bundle.document), text)

        val target = devices.newDevice().apply { seedLibrary() }
        val importer = DataTransferController(target.store())
        importer.read { ByteArrayInputStream(output.toByteArray()) }
        val plan = (importer.state.value as DataTransferState.ImportReady).plan
        assertEquals(1, plan.historyEvents.size)
        assertTrue(target.store().collect().document.history.events.isEmpty())
        importer.import()
        assertTrue(importer.state.value is DataTransferState.Imported)
        assertEquals(1, target.store().collect().document.history.events.size)
    }

    @Test(timeout = 20000)
    fun everyRejectedFileLeavesTheDeviceExactlyAsItWas() = runBlocking {
        val target = devices.newDevice().apply { seedUserData() }
        val before = target.store().collect().document
        val valid = encodeUserData(before)
        val cases = mapOf(
            ImportRejection.CORRUPT to valid.dropLast(30).toByteArray(),
            ImportRejection.NOT_USER_DATA to """{"hello":"world"}""".toByteArray(),
            ImportRejection.UNSUPPORTED_VERSION to valid.replace("\"schemaVersion\": 1", "\"schemaVersion\": 9").toByteArray(),
            ImportRejection.INVALID_CONTENT to valid.replace("\"theme\": \"LIGHT\"", "\"theme\": \"RED\"").toByteArray(),
            ImportRejection.TOO_LARGE to ByteArray(UserDataCodec.MAX_BYTES + 1),
        )
        for ((reason, bytes) in cases) {
            val controller = DataTransferController(target.store())
            controller.read { ByteArrayInputStream(bytes) }
            assertEquals(reason.name, DataTransferState.Rejected(reason), controller.state.value)
            controller.import()
            assertEquals(reason.name, DataTransferState.Rejected(reason), controller.state.value)
            assertEquals(reason.name, before, target.store().collect().document)
        }
        assertEquals(ThemeMode.LIGHT, before.settings.theme)
    }

    @Test(timeout = 20000)
    fun aFailedExportIsReportedAndItsFileDeleted() = runBlocking {
        val controller = DataTransferController(devices.newDevice().apply { seedUserData() }.store())
        controller.prepareExport()
        val deleted = AtomicInteger()
        controller.export({ throw IOException("no space") }, { deleted.incrementAndGet() })
        assertEquals(DataTransferState.ExportFailed, controller.state.value)
        assertEquals(1, deleted.get())
    }

    @Test(timeout = 20000)
    fun cancellingAnExportIsReportedAndItsFileDeleted() = runBlocking {
        val controller = DataTransferController(devices.newDevice().apply { seedUserData() }.store())
        controller.prepareExport()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val deleted = AtomicInteger()
        val sink = object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) {
                blocked.countDown()
                release.await()
            }
        }
        val job = scope.launch { controller.export({ sink }, { deleted.incrementAndGet() }) }
        assertTrue(blocked.await(10, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()
        assertEquals(DataTransferState.Cancelled, controller.state.value)
        assertEquals(1, deleted.get())
    }

    @Test(timeout = 20000)
    fun anImportThatIsCancelledWhileApplyingStillFinishesEveryStore() = runBlocking {
        val source = devices.newDevice().apply { seedUserData() }
        val output = ByteArrayOutputStream()
        DataTransferController(source.store()).apply {
            prepareExport()
            export({ output }, { error("Nothing to delete") })
        }
        val target = devices.newDevice().apply { seedLibrary() }
        val importer = DataTransferController(target.store())
        importer.read { ByteArrayInputStream(output.toByteArray()) }

        val job = launch(start = CoroutineStart.UNDISPATCHED) { importer.import() }
        job.cancel()
        job.join()

        val restored = target.store().collect().document
        assertEquals(1, restored.playlists.size)
        assertEquals(1, restored.history.events.size)
        assertEquals(1, restored.deviceProfiles.profiles.size)
        assertEquals(ThemeMode.LIGHT, restored.settings.theme)
    }
}

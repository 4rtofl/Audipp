package com.audipp.ui.settings

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.audipp.data.export.ExportBundle
import com.audipp.data.export.UserDataDevices
import com.audipp.domain.device.ComponentKind
import com.audipp.domain.device.DeviceComponent
import com.audipp.domain.export.encodeUserData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** どのプロファイルにも紐付かない構成機器だけがある端末で、確認画面に実際に出る文言を検査する。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DataTransferPreviewTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val devices = UserDataDevices(RuntimeEnvironment.getApplication(), scope) { temporary.newFolder() }

    @After
    fun tearDown() {
        devices.close()
        scope.cancel()
    }

    @Test
    @Config(qualifiers = "ja")
    fun unlinkedComponentsAreDisclosedInJapanese() {
        val bundle = unlinkedComponents()
        val export = textsOf { ExportPreview(bundle) }
        assertContains(export, "機器プロファイル 0 件")
        assertContains(export, "構成機器 2 件")
        assertContains(export, "紐付けていないものも含む")
        assertContains(export, "メモ")
        assertContains(export, "USB シリアル番号のハッシュ")
        assertContains(importTexts(bundle), "構成機器 2 件")
    }

    @Test
    @Config(qualifiers = "en")
    fun unlinkedComponentsAreDisclosedInEnglish() {
        val bundle = unlinkedComponents()
        val export = textsOf { ExportPreview(bundle) }
        assertContains(export, "0 device profiles")
        assertContains(export, "2 device components")
        assertContains(export, "not linked to a profile")
        assertContains(export, "notes")
        assertContains(export, "hashes of USB serial numbers")
        assertContains(importTexts(bundle), "2 device components")
    }

    private fun unlinkedComponents(): ExportBundle = runBlocking {
        val device = devices.newDevice()
        device.devices.saveComponent(
            DeviceComponent(ComponentKind.DAC, "dac", usbSerialHash = "a".repeat(64), notes = "private note"),
        )
        device.devices.saveComponent(DeviceComponent(ComponentKind.DAC, "spare"))
        device.store().collect().also {
            assertEquals(0, it.document.deviceProfiles.profiles.size)
            val file = encodeUserData(it.document)
            assertContains(file, "private note")
            assertContains(file, "a".repeat(64))
        }
    }

    private fun importTexts(bundle: ExportBundle): String {
        val plan = runBlocking { devices.newDevice().store().preview(bundle.document) }
        return textsOf { ImportPreview(plan) }
    }

    private fun textsOf(content: @Composable () -> Unit): String {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val view = ComposeView(activity).apply { setContent { Column { content() } } }
        activity.setContentView(view)
        shadowOf(Looper.getMainLooper()).idle()
        val root = (view as ViewGroup).getChildAt(0) as RootForTest
        return texts(root.semanticsOwner.unmergedRootSemanticsNode).joinToString("\n")
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)

    private fun assertContains(text: String, expected: String) =
        assertTrue("「$expected」がない:\n$text", expected in text)
}

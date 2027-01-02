package com.audipp.ui.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.audipp.data.preferences.CustomTheme
import com.audipp.data.preferences.PreferenceOperation
import com.audipp.data.preferences.ThemeColors
import com.audipp.data.preferences.PreferenceStore
import com.audipp.domain.model.ThemeMode
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeSettingsControllerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test(timeout = 10000)
    fun systemDefaultAndAllSelectionsSurviveControllerAndStoreRecreation() = runBlocking {
        val file = File(temporary.root, "settings.preferences_pb")
        for (mode in ThemeMode.entries) {
            withStore(file) { raw ->
                val controller = ThemeSettingsController(PreferenceStore(raw))
                observing(controller) {
                    if (mode == ThemeMode.SYSTEM) assertEquals(ThemeMode.SYSTEM, controller.state.value.theme)
                    controller.select(mode)
                    assertEquals(mode, controller.state.value.theme)
                    assertFalse(controller.state.value.saving)
                    assertNull(controller.state.value.failure)
                }
            }
            withStore(file) { raw ->
                val reopened = ThemeSettingsController(PreferenceStore(raw))
                observing(reopened) { assertEquals(mode, reopened.state.value.theme) }
            }
        }
    }

    @Test(timeout = 10000)
    fun writeFailureKeepsSavedChoiceAndCanBeRetried() = runBlocking {
        withStore { raw ->
            PreferenceStore(raw).setTheme(ThemeMode.DARK)
            var fail = true
            val injected = object : DataStore<Preferences> by raw {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    if (fail) throw IOException("private/path")
                    return raw.updateData(transform)
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(injected))
            observing(controller) {
                controller.select(ThemeMode.LIGHT)
                assertEquals(ThemeMode.DARK, controller.state.value.theme)
                assertEquals(PreferenceOperation.WRITE, controller.state.value.failure)
                assertEquals(ThemeMode.LIGHT, controller.state.value.failedTheme)
                assertFalse(controller.state.value.saving)
                fail = false
                controller.select(controller.state.value.failedTheme!!)
                assertEquals(ThemeMode.LIGHT, controller.state.value.theme)
                assertNull(controller.state.value.failure)
            }
        }
    }

    @Test(timeout = 10000)
    fun readFailureIsNotAnEmptyStoreAndRetryLoadsSavedChoice() = runBlocking {
        withStore { raw ->
            PreferenceStore(raw).setTheme(ThemeMode.DARK)
            var fail = true
            val injected = object : DataStore<Preferences> by raw {
                override val data: Flow<Preferences> = flow {
                    if (fail) throw IOException("private/path")
                    emitAll(raw.data)
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(injected))
            controller.observe()
            assertNull(controller.state.value.theme)
            assertEquals(PreferenceOperation.READ, controller.state.value.failure)
            controller.select(ThemeMode.LIGHT)
            assertEquals(ThemeMode.DARK, PreferenceStore(raw).data.first().theme)
            fail = false
            observing(controller) {
                assertEquals(ThemeMode.DARK, controller.state.value.theme)
                assertNull(controller.state.value.failure)
            }
        }
    }

    @Test(timeout = 10000)
    fun invalidOrFutureSettingsArePreservedAndSelectionIsRefused() = runBlocking {
        for ((version, value) in listOf(1 to "invalid", 2 to "DARK")) {
            withStore { raw ->
                raw.edit {
                    it[intPreferencesKey("schema_version")] = version
                    it[stringPreferencesKey("theme")] = value
                }
                val before = raw.data.first()
                val controller = ThemeSettingsController(PreferenceStore(raw))
                controller.observe()
                controller.select(ThemeMode.LIGHT)
                assertNull(controller.state.value.theme)
                assertEquals(PreferenceOperation.READ, controller.state.value.failure)
                assertEquals(before, raw.data.first())
            }
        }
    }

    @Test(timeout = 10000)
    fun pendingWriteDoesNotReportSuccessOrAcceptAnotherSelectionAndCancellationReloadsTruth() = runBlocking {
        withStore { raw ->
            val entered = CompletableDeferred<Unit>()
            val blocked = object : DataStore<Preferences> by raw {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    entered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    return raw.updateData(transform)
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(blocked))
            observing(controller) {
                coroutineScope {
                    val write = launch { controller.select(ThemeMode.DARK) }
                    entered.await()
                    assertTrue(controller.state.value.saving)
                    assertEquals(ThemeMode.SYSTEM, controller.state.value.theme)
                    controller.select(ThemeMode.LIGHT)
                    write.cancelAndJoin()
                    assertTrue(write.isCancelled)
                    assertFalse(controller.state.value.saving)
                    assertNull(controller.state.value.failure)
                }
            }
            val reopened = ThemeSettingsController(PreferenceStore(raw))
            observing(reopened) { assertEquals(ThemeMode.SYSTEM, reopened.state.value.theme) }
        }
    }

    @Test(timeout = 10000)
    fun cancellationAfterDiskCommitIsRecoveredByNewObserver() = runBlocking {
        withStore { raw ->
            val committed = CompletableDeferred<Unit>()
            val delayed = object : DataStore<Preferences> by raw {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val result = raw.updateData(transform)
                    committed.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    return result
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(delayed))
            observing(controller) {
                coroutineScope {
                    val write = launch { controller.select(ThemeMode.DARK) }
                    committed.await()
                    write.cancelAndJoin()
                    assertNull(controller.state.value.failure)
                }
            }
            val reopened = ThemeSettingsController(PreferenceStore(raw))
            observing(reopened) { assertEquals(ThemeMode.DARK, reopened.state.value.theme) }
        }
    }

    @Test(timeout = 10000)
    fun 両配色を作成して再起動後も編集と切替と削除と既定復帰ができる() = runBlocking {
        val file = File(temporary.root, "themes.preferences_pb")
        val custom = CustomTheme(light = ThemeColors(accent = 0x225588), dark = ThemeColors(text = 0xffffff))
        val unreadable = CustomTheme(dark = ThemeColors(background = 0xff0000, text = 0xff0000))
        withStore(file) { raw ->
            val controller = ThemeSettingsController(PreferenceStore(raw))
            observing(controller) {
                controller.select(ThemeMode.DARK)
                controller.changeCustomThemes { it.save(null, custom) }
                controller.customThemes.filterNotNull().first { it.active == custom }
                controller.changeCustomThemes { it.save(null, CustomTheme()) }
                controller.customThemes.filterNotNull().first { it.selected == 2 }
                controller.changeCustomThemes { it.select(1) }
                controller.customThemes.filterNotNull().first { it.selected == 1 }
                controller.changeCustomThemes { it.save(1, unreadable) }
                controller.customThemes.filterNotNull().first { it.active == unreadable }
            }
        }
        withStore(file) { raw ->
            val reopened = ThemeSettingsController(PreferenceStore(raw))
            observing(reopened) {
                assertEquals(ThemeMode.DARK, reopened.state.value.theme)
                assertEquals(unreadable, reopened.customThemes.value?.active)
                reopened.changeCustomThemes { it.select(null) }
                val restored = reopened.customThemes.filterNotNull().first { it.selected == null }
                assertNull(restored.active)
                assertEquals(2, restored.themes.size)
                reopened.changeCustomThemes { it.select(1) }
                reopened.customThemes.filterNotNull().first { it.selected == 1 }
                reopened.changeCustomThemes { it.remove(1) }
                assertEquals(setOf(2), reopened.customThemes.filterNotNull().first { it.selected == null }.themes.keys)
            }
        }
    }

    @Test(timeout = 10000)
    fun カスタムテーマの保存に失敗しても再試行まで保存済みの選択を保つ() = runBlocking {
        withStore { raw ->
            var fail = true
            val injected = object : DataStore<Preferences> by raw {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    if (fail) throw IOException("fixture")
                    return raw.updateData(transform)
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(injected))
            observing(controller) {
                controller.changeCustomThemes { it.save(null, CustomTheme()) }
                assertEquals(PreferenceOperation.WRITE, controller.state.value.failure)
                assertNull(controller.customThemes.value?.active)
                fail = false
                controller.retryWrite()
                assertEquals(CustomTheme(), controller.customThemes.filterNotNull().first { it.selected == 1 }.active)
                assertNull(controller.state.value.failure)
            }
        }
    }

    @Test(timeout = 10000)
    fun 保存を中断した場合は遅れて成功扱いにせず再試行できる() = runBlocking {
        withStore { raw ->
            val entered = CompletableDeferred<Unit>()
            var blockWrite = true
            val injected = object : DataStore<Preferences> by raw {
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    if (blockWrite) {
                        entered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                    return raw.updateData(transform)
                }
            }
            val controller = ThemeSettingsController(PreferenceStore(injected))
            observing(controller) {
                coroutineScope {
                    val interrupted = launch { controller.changeCustomThemes { it.save(null, CustomTheme()) } }
                    entered.await()
                    assertTrue(controller.state.value.saving)
                    controller.changeCustomThemes { it.save(null, CustomTheme(light = ThemeColors(text = 0))) }
                    interrupted.cancelAndJoin()
                    assertFalse(controller.state.value.saving)
                    assertNull(controller.state.value.failure)
                    assertTrue(requireNotNull(controller.customThemes.value).themes.isEmpty())
                }
                blockWrite = false
                controller.changeCustomThemes { it.save(null, CustomTheme()) }
                assertEquals(setOf(1), controller.customThemes.filterNotNull().first { it.selected == 1 }.themes.keys)
            }
        }
    }

    @Test(timeout = 10000)
    fun 不正値と未知版があってもモードを読み書きでき元データを保持する() = runBlocking {
        val key = stringPreferencesKey("custom_themes")
        val modeKey = stringPreferencesKey("theme")
        for (value in listOf(
            """{"version":2}""",
            """{"version":1,"themes":{"1":{"light":{"text":16777216}}},"selected":1}""",
            """{"version":1,"themes":{"1":{"light":{"text":-1}}}}""",
            """{"version":1,"selected":99}""",
            """{"themes":{}}""",
        )) {
            withStore { raw ->
                raw.edit {
                    it[intPreferencesKey("schema_version")] = 1
                    it[modeKey] = ThemeMode.DARK.name
                    it[key] = value
                }
                val controller = ThemeSettingsController(PreferenceStore(raw))
                observing(controller) {
                    assertEquals(ThemeMode.DARK, controller.state.value.theme)
                    assertNull(controller.state.value.failure)
                    assertNull(controller.customThemes.value)
                    assertEquals(value, raw.data.first()[key])

                    for (mode in listOf(ThemeMode.LIGHT, ThemeMode.SYSTEM, ThemeMode.DARK)) {
                        controller.select(mode)
                        val stored = raw.data.first()
                        assertEquals(mode, controller.state.value.theme)
                        assertEquals(mode.name, stored[modeKey])
                        assertEquals(value, stored[key])
                    }
                }
            }
        }
    }

    @Test(timeout = 10000)
    fun 明示的な既定復帰と新規保存で読み取れないテーマを置き換えられる() = runBlocking {
        val key = stringPreferencesKey("custom_themes")
        val values = listOf(
            """{"version":1,"themes":{"1":{"light":{"text":16777216}}},"selected":1}""",
            """{"version":2,"future":true}""",
        )
        val replacement = CustomTheme(light = ThemeColors(text = 0))
        for (value in values) {
            for (create in listOf(false, true)) {
                withStore { raw ->
                    raw.edit {
                        it[intPreferencesKey("schema_version")] = 1
                        it[stringPreferencesKey("theme")] = ThemeMode.DARK.name
                        it[key] = value
                    }
                    val controller = ThemeSettingsController(PreferenceStore(raw))
                    observing(controller) {
                        assertNull(controller.customThemes.value)
                        val recovered = if (create) {
                            controller.changeCustomThemes { it.save(null, replacement) }
                            controller.customThemes.filterNotNull().first { it.active == replacement }
                        } else {
                            controller.changeCustomThemes { it.select(null) }
                            controller.customThemes.filterNotNull().first { it.selected == null }
                        }
                        assertEquals(1, recovered.version)
                        assertEquals(if (create) setOf(1) else emptySet<Int>(), recovered.themes.keys)
                        assertEquals(ThemeMode.DARK, controller.state.value.theme)
                        assertNull(controller.state.value.failure)
                        assertFalse(value == raw.data.first()[key])
                    }
                }
            }
        }
    }

    @Test
    fun 六桁の色だけを受け付ける() {
        assertEquals(0x1a2b3c, parseThemeRgb("#1A2b3c"))
        assertEquals(0, parseThemeRgb("000000"))
        assertEquals(0x1a2b3c, parseThemeRgb("  #1A2b3c \t"))
        assertEquals(0x123456, parseThemeRgb(" 123456 "))
        for (invalid in listOf("", "  ", "1a 2b3c", "#abc", "0x123456", "ff123456", "<script>", "１２３４５６", "-12345")) {
            assertNull(parseThemeRgb(invalid))
        }
    }

    private suspend fun observing(controller: ThemeSettingsController, block: suspend () -> Unit) = coroutineScope {
        val observer = launch(start = CoroutineStart.UNDISPATCHED) { controller.observe() }
        try {
            controller.state.first { it.theme != null || it.failure != null }
            block()
        } finally {
            observer.cancelAndJoin()
        }
    }

    private suspend fun withStore(
        file: File = File(temporary.newFolder(), "settings.preferences_pb"),
        block: suspend (DataStore<Preferences>) -> Unit,
    ) {
        val job = SupervisorJob()
        val raw = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        try {
            block(raw)
        } finally {
            job.cancelAndJoin()
        }
    }
}

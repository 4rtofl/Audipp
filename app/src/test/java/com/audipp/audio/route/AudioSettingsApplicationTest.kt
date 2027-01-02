package com.audipp.audio.route

import com.audipp.audio.route.AudioSettingsFailure.Rejected
import com.audipp.audio.route.AudioSettingsFailure.Unknown
import com.audipp.domain.device.BufferSettings
import com.audipp.domain.device.OutputBackend
import com.audipp.domain.device.VolumeSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AudioSettingsApplicationTest {
    private val application = AudioSettingsApplication(OutputBackend.CUSTOM_USB)
    private val observedBuffer = AppliedBufferSettings(81, 251)
    private val rejected = Rejected(Rejected.Rejection.OS_REJECTED)
    private val routeLost = Unknown(Unknown.Cause.ROUTE_LOST)

    @Test
    fun `新規要求だけに既定値を補いすべての選択肢を受理する`() {
        val defaults = checkNotNull(application.begin()).request.buffer
        assertEquals(BufferSettings(80, 250), defaults)
        assertEquals(BufferSettings(null, null), BufferSettings())

        for (software in listOf(40, 80, 160)) {
            for (prebuffer in listOf(0, 250, 500, 1_000)) {
                val change = checkNotNull(AudioSettingsApplication(OutputBackend.CUSTOM_USB)
                    .begin(software, prebuffer))
                assertEquals(BufferSettings(software, prebuffer), change.request.buffer)
            }
        }
    }

    @Test
    fun `不正値を拒否し既に確認した設定を保持する`() {
        val original = checkNotNull(application.begin())
        application.completeAfterSafetyCheck(original, observedBuffer, null)
        val previous = (application.state as AudioSettingsState.Completed).applied
        val expected = AudioSettingsState.Failed(Rejected(Rejected.Rejection.INVALID_VALUE), previous)

        assertNull(application.begin(softwareMs = 50))
        assertEquals(expected, application.state)
        assertNull(application.begin(prebufferMs = -1))
        assertEquals(expected, application.state)
        assertNull(application.begin(digitalGainDb = -90.5))
        assertEquals(expected, application.state)
        assertNull(application.begin(digitalGainDb = 0.5))
        assertEquals(expected, application.state)
        assertNull(application.begin(digitalGainDb = -10.2))
        assertEquals(expected, application.state)
        assertNull(application.begin(androidVolumeStep = -1))
        assertEquals(expected, application.state)
        assertNull(application.begin(hardwareVolume = Double.NaN, hardwareVolumeUnit = "device"))
        assertEquals(expected, application.state)
        assertNull(application.begin(hardwareVolume = 3.0))
        assertEquals(expected, application.state)
        assertSame(original.request, application.requested)
    }

    @Test
    fun `適用結果に実際に受け取った時間と独立した音量単位を保持する`() {
        val change = checkNotNull(application.begin(
            digitalGainDb = -90.0, androidVolumeStep = 4, hardwareVolume = 83.0,
            hardwareVolumeUnit = "device", muted = true,
        ))
        assertEquals(VolumeSettings(-90.0, 4, 83.0, "device", true), change.request.volume)

        application.completeAfterSafetyCheck(change, observedBuffer, VolumeSettings(0.0, 3, 40.0, "device", false))

        assertSame(change.request, application.requested)
        assertEquals(
            AudioSettingsState.Completed(AppliedAudioSettings(
                SettingApplication.Applied(observedBuffer),
                SettingApplication.Applied(AppliedVolumeSettings(0.0, 3, 40.0, "device", false)),
            )),
            application.state,
        )
    }

    @Test
    fun `標準Media3のバッファは適用不可で空の音量観測は不明になる`() {
        val standard = AudioSettingsApplication(OutputBackend.ANDROID_STANDARD)
        val change = checkNotNull(standard.begin())
        standard.completeAfterSafetyCheck(change, observedBuffer, VolumeSettings())
        assertEquals(
            AudioSettingsState.Completed(AppliedAudioSettings(
                SettingApplication.NotApplicable, SettingApplication.Unknown,
            )),
            standard.state,
        )
    }

    @Test
    fun `未観測の値を要求値で補わず単位のない機器音量を不明にする`() {
        val change = checkNotNull(application.begin(digitalGainDb = -12.5))
        application.completeAfterSafetyCheck(change, null, VolumeSettings(androidVolumeStep = 5, hardwareVolume = 10.0))
        assertEquals(
            AudioSettingsState.Completed(AppliedAudioSettings(
                SettingApplication.Unknown,
                SettingApplication.Applied(AppliedVolumeSettings(null, 5, null, null, null)),
            )),
            application.state,
        )
    }

    @Test
    fun `OS拒否は復旧の確認まで旧設定を有効にせず確認後に旧設定を戻す`() {
        val original = checkNotNull(application.begin())
        application.completeAfterSafetyCheck(original, observedBuffer, null)
        val previous = (application.state as AudioSettingsState.Completed).applied

        val change = checkNotNull(application.begin(softwareMs = 160))
        application.fail(change, rejected)
        val rollback = AudioSettingsState.RollbackRequired(change, rejected, previous)
        assertEquals(rollback, application.state)
        assertNull(application.begin())
        application.completeAfterSafetyCheck(change, AppliedBufferSettings(160, 250), null)
        application.completeRollback(original, restoredSafely = true)
        assertEquals(rollback, application.state)

        application.completeRollback(change, restoredSafely = true)
        assertEquals(AudioSettingsState.Failed(rejected, previous), application.state)
        assertSame(change.request, application.requested)
    }

    @Test
    fun `復旧不能または旧設定がない場合は安全停止を要求する`() {
        val original = checkNotNull(application.begin())
        application.completeAfterSafetyCheck(original, observedBuffer, null)
        val change = checkNotNull(application.begin())
        val timeout = Unknown(Unknown.Cause.TIMEOUT)
        application.fail(change, timeout)
        application.completeRollback(change, restoredSafely = false)
        assertEquals(AudioSettingsState.StopRequired(timeout), application.state)
        assertNull(application.begin())

        val withoutPrevious = AudioSettingsApplication(OutputBackend.CUSTOM_USB)
        val first = checkNotNull(withoutPrevious.begin())
        withoutPrevious.fail(first, rejected)
        assertEquals(AudioSettingsState.StopRequired(rejected), withoutPrevious.state)
    }

    @Test
    fun `取消後に再試行しても取消済みの応答は反映しない`() {
        val original = checkNotNull(application.begin())
        application.completeAfterSafetyCheck(original, observedBuffer, null)
        val change = checkNotNull(application.begin())
        val cancelled = Unknown(Unknown.Cause.CANCELLED)
        application.fail(change, cancelled)
        application.completeRollback(change, restoredSafely = true)

        val retry = checkNotNull(application.begin(prebufferMs = 0))
        assertNull(application.begin())
        application.completeAfterSafetyCheck(change, observedBuffer, null)
        application.fail(change, rejected)
        assertSame(retry, application.state)
        application.completeAfterSafetyCheck(retry, AppliedBufferSettings(80, 0), null)
        assertEquals(
            AudioSettingsState.Completed(AppliedAudioSettings(
                SettingApplication.Applied(AppliedBufferSettings(80, 0)), SettingApplication.Unknown,
            )),
            application.state,
        )
    }

    @Test
    fun `変更中の切断で遅い成功を無効にし再接続先にも反映しない`() {
        val change = checkNotNull(application.begin())
        application.invalidateRoute()
        application.completeAfterSafetyCheck(change, observedBuffer, null)
        assertEquals(AudioSettingsState.StopRequired(routeLost), application.state)
        assertNull(application.begin())

        val reconnected = AudioSettingsApplication(OutputBackend.CUSTOM_USB)
        val newChange = checkNotNull(reconnected.begin())
        reconnected.completeAfterSafetyCheck(change, observedBuffer, null)
        assertSame(newChange, reconnected.state)
    }

    @Test
    fun `復旧中の切断で旧音量を再び有効にしない`() {
        val original = checkNotNull(application.begin())
        application.completeAfterSafetyCheck(original, observedBuffer, VolumeSettings(digitalGainDb = -20.0))
        val change = checkNotNull(application.begin())
        application.fail(change, rejected)
        application.invalidateRoute()
        application.completeRollback(change, restoredSafely = true)
        assertEquals(AudioSettingsState.StopRequired(routeLost), application.state)
    }
}

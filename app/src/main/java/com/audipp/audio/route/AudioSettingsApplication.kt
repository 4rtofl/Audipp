package com.audipp.audio.route

import com.audipp.domain.device.BufferSettings
import com.audipp.domain.device.OutputBackend
import com.audipp.domain.device.VolumeSettings

internal data class AudioSettingsRequest(val buffer: BufferSettings, val volume: VolumeSettings)

internal data class AppliedBufferSettings(val softwareMs: Int, val prebufferMs: Int) {
    init {
        require(softwareMs > 0 && prebufferMs >= 0)
    }
}

internal data class AppliedVolumeSettings(
    val digitalGainDb: Double?,
    val androidVolumeStep: Int?,
    val hardwareVolume: Double?,
    val hardwareVolumeUnit: String?,
    val muted: Boolean?,
)

internal sealed interface SettingApplication<out T> {
    data class Applied<T>(val value: T) : SettingApplication<T>
    data object NotApplicable : SettingApplication<Nothing>
    data object Unknown : SettingApplication<Nothing>
}

internal data class AppliedAudioSettings(
    val buffer: SettingApplication<AppliedBufferSettings>,
    val volume: SettingApplication<AppliedVolumeSettings>,
)

internal sealed interface AudioSettingsFailure {
    data class Rejected(val reason: Rejection) : AudioSettingsFailure {
        enum class Rejection { INVALID_VALUE, OS_REJECTED }
    }

    data class Unknown(val reason: Cause) : AudioSettingsFailure {
        enum class Cause { CANCELLED, TIMEOUT, ROUTE_LOST }
    }
}

internal sealed interface AudioSettingsState {
    data object Idle : AudioSettingsState
    class Applying(val request: AudioSettingsRequest) : AudioSettingsState
    data class Completed(val applied: AppliedAudioSettings) : AudioSettingsState

    data class Failed(
        val failure: AudioSettingsFailure,
        val previous: AppliedAudioSettings?,
    ) : AudioSettingsState

    data class RollbackRequired(
        val change: Applying,
        val failure: AudioSettingsFailure,
        val target: AppliedAudioSettings,
    ) : AudioSettingsState

    data class StopRequired(val failure: AudioSettingsFailure) : AudioSettingsState
}

// 経路を所有するスレッドで扱い、切断・経路変更後は新しい安全確認に紐づく別インスタンスを使う。
internal class AudioSettingsApplication(private val backend: OutputBackend) {
    var state: AudioSettingsState = AudioSettingsState.Idle
        private set
    var requested: AudioSettingsRequest? = null
        private set
    private var lastApplied: AppliedAudioSettings? = null

    fun begin(
        softwareMs: Int = BufferSettings.DEFAULT_SOFTWARE_MS,
        prebufferMs: Int = BufferSettings.DEFAULT_PREBUFFER_MS,
        digitalGainDb: Double? = null,
        androidVolumeStep: Int? = null,
        hardwareVolume: Double? = null,
        hardwareVolumeUnit: String? = null,
        muted: Boolean? = null,
    ): AudioSettingsState.Applying? {
        when (state) {
            is AudioSettingsState.Applying, is AudioSettingsState.RollbackRequired,
            is AudioSettingsState.StopRequired -> return null
            else -> Unit
        }
        val request = try {
            require((hardwareVolume == null) == (hardwareVolumeUnit == null))
            AudioSettingsRequest(
                BufferSettings(softwareMs = softwareMs, prebufferMs = prebufferMs),
                VolumeSettings(digitalGainDb, androidVolumeStep, hardwareVolume, hardwareVolumeUnit, muted),
            )
        } catch (_: IllegalArgumentException) {
            state = AudioSettingsState.Failed(
                AudioSettingsFailure.Rejected(AudioSettingsFailure.Rejected.Rejection.INVALID_VALUE),
                lastApplied,
            )
            return null
        }
        requested = request
        return AudioSettingsState.Applying(request).also { state = it }
    }

    fun completeAfterSafetyCheck(
        change: AudioSettingsState.Applying,
        buffer: AppliedBufferSettings?,
        volume: VolumeSettings?,
    ) {
        if (state !== change) return
        val appliedBuffer = when {
            backend == OutputBackend.ANDROID_STANDARD -> SettingApplication.NotApplicable
            buffer != null -> SettingApplication.Applied(buffer)
            else -> SettingApplication.Unknown
        }
        val observedVolume = volume?.let {
            val hasHardwareVolume = it.hardwareVolume != null && it.hardwareVolumeUnit != null
            AppliedVolumeSettings(
                it.digitalGainDb, it.androidVolumeStep,
                it.hardwareVolume.takeIf { hasHardwareVolume },
                it.hardwareVolumeUnit.takeIf { hasHardwareVolume },
                it.muted,
            ).takeIf { values ->
                values.digitalGainDb != null || values.androidVolumeStep != null ||
                    values.hardwareVolume != null || values.muted != null
            }
        }
        val appliedVolume = observedVolume?.let { SettingApplication.Applied(it) } ?: SettingApplication.Unknown
        val applied = AppliedAudioSettings(appliedBuffer, appliedVolume)
        lastApplied = applied.takeIf {
            appliedBuffer is SettingApplication.Applied || appliedVolume is SettingApplication.Applied
        }
        state = AudioSettingsState.Completed(applied)
    }

    fun fail(change: AudioSettingsState.Applying, failure: AudioSettingsFailure) {
        if (state !== change) return
        val previous = lastApplied
        state = if (previous == null) AudioSettingsState.StopRequired(failure)
        else AudioSettingsState.RollbackRequired(change, failure, previous)
    }

    fun completeRollback(change: AudioSettingsState.Applying, restoredSafely: Boolean) {
        val recovery = state as? AudioSettingsState.RollbackRequired ?: return
        if (recovery.change !== change) return
        if (restoredSafely) {
            state = AudioSettingsState.Failed(recovery.failure, recovery.target)
        } else {
            lastApplied = null
            state = AudioSettingsState.StopRequired(recovery.failure)
        }
    }

    fun invalidateRoute() {
        lastApplied = null
        state = AudioSettingsState.StopRequired(
            AudioSettingsFailure.Unknown(AudioSettingsFailure.Unknown.Cause.ROUTE_LOST),
        )
    }
}

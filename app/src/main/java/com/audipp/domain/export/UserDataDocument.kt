package com.audipp.domain.export

import com.audipp.domain.device.AudioPresetSettings
import com.audipp.domain.device.ComponentKind
import com.audipp.domain.device.ComponentRole
import com.audipp.domain.device.RegistryEvidence
import com.audipp.domain.device.VolumeSettings
import com.audipp.domain.model.Measured
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.ThemeMode
import kotlinx.serialization.Serializable

/**
 * 本人データの書き出し形式。人が読める JSON で、秘密・音源・SAF URI は載せない。
 * `title` / `artist` は読み手のための表示用で、読み込みでは使わない。
 */
@Serializable
data class UserDataDocument(
    val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAtUtcMs: Long,
    val settings: ExportedSettings,
    val playlists: List<ExportedPlaylist>,
    val history: ExportedHistory,
    val deviceProfiles: ExportedDeviceProfiles,
) {
    companion object {
        const val FORMAT = "audipp-user-data"
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
data class ExportedSettings(
    val theme: ThemeMode,
    val visualizerEnabled: Boolean,
    val visualizerFramesPerSecond: Int,
)

@Serializable
data class ExportedPlaylist(
    val id: String,
    val name: String,
    val createdAtUtcMs: Long,
    val updatedAtUtcMs: Long,
    val revision: Long,
    val entries: List<ExportedPlaylistEntry>,
)

@Serializable
data class ExportedPlaylistEntry(
    val entryId: String,
    val variantId: String,
    val title: String? = null,
    val artist: String? = null,
)

@Serializable
data class ExportedHistory(
    /** 全履歴削除ごとに増える世代。これより古い世代の書き出しからは履歴を戻さない。 */
    val deletionGeneration: Long,
    /** 終了時刻のある試行だけ。終了時刻のない試行は、移行先で途中の値のまま固まるため書き出さない。 */
    val events: List<ExportedPlayEvent>,
)

@Serializable
data class ExportedPlayEvent(
    val id: String,
    val sessionId: String,
    val entryId: String,
    val trackId: String,
    val variantId: String,
    val sourceId: String,
    val sourceKind: SourceKind,
    val codec: String?,
    val startUtcMs: Long,
    val timeZone: String,
    val sourceDurationMs: Long?,
    val endUtcMs: Long,
    val playedMs: Long,
    val qualified: Boolean,
    val title: String? = null,
    val artist: String? = null,
    val segments: List<ExportedPlaySegment>,
)

@Serializable
data class ExportedPlaySegment(
    val id: String,
    val startUtcMs: Long,
    val timeZone: String,
    val listenedMs: Long,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val speed: Double,
    val routeId: String?,
    val profileId: String?,
)

@Serializable
data class ExportedDeviceProfiles(
    val components: List<ExportedComponent>,
    val profiles: List<ExportedProfile>,
)

@Serializable
data class ExportedComponent(
    val id: String,
    val kind: ComponentKind,
    val manufacturer: Measured<String>? = null,
    val product: Measured<String>? = null,
    val vendorId: Measured<Int>? = null,
    val productId: Measured<Int>? = null,
    val usbSerialHash: String? = null,
    val notes: String? = null,
    val evidence: List<RegistryEvidence> = emptyList(),
)

@Serializable
data class ExportedProfile(
    val id: String,
    val displayName: String,
    val createdAtEpochMs: Long,
    val components: List<ExportedProfileComponent>,
    val presets: List<ExportedPreset>,
)

@Serializable
data class ExportedProfileComponent(val componentId: String, val role: ComponentRole)

@Serializable
data class ExportedPreset(
    val id: String,
    val displayName: String,
    val revision: Long,
    val settings: AudioPresetSettings,
    val defaultVolume: VolumeSettings? = null,
    val initialVolume: VolumeSettings? = null,
    val safeVolume: VolumeSettings? = null,
    val physicalGainNote: String? = null,
)

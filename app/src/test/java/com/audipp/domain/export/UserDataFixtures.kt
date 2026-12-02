package com.audipp.domain.export

import com.audipp.domain.device.AudioPresetSettings
import com.audipp.domain.device.CapabilityClaim
import com.audipp.domain.device.ComponentKind
import com.audipp.domain.device.ComponentRole
import com.audipp.domain.device.DspSettings
import com.audipp.domain.device.MeasurementConditions
import com.audipp.domain.device.RegistryEvidence
import com.audipp.domain.device.RegistryOrigin
import com.audipp.domain.device.VolumeSettings
import com.audipp.domain.model.EvidenceLevel
import com.audipp.domain.model.Measured
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.ThemeMode
import java.io.ByteArrayOutputStream

internal val manufacturerEvidence = RegistryEvidence(
    RegistryOrigin.MANUFACTURER,
    Measured(CapabilityClaim(supported = true), EvidenceLevel.SOURCE, "manual", 1),
)

internal val measuredEvidence = RegistryEvidence(
    RegistryOrigin.MEASUREMENT,
    Measured(CapabilityClaim(supported = true), EvidenceLevel.APP_OBSERVED, "probe", 2),
    MeasurementConditions(1, 35, AudioPresetSettings(), "procedure"),
)

internal fun event(id: String, vararg segmentIds: String) = ExportedPlayEvent(
    id = id, sessionId = "session", entryId = "entry-$id", trackId = "track", variantId = "variant-a",
    sourceId = "source", sourceKind = SourceKind.LOCAL, codec = "flac", startUtcMs = 1_000,
    timeZone = "Asia/Tokyo", sourceDurationMs = 1_000, endUtcMs = 2_000, playedMs = 600L * segmentIds.size,
    qualified = segmentIds.isNotEmpty(), title = "Title", artist = "Artist",
    segments = segmentIds.map { ExportedPlaySegment(it, 1_000, "Asia/Tokyo", 600, 0, 600, 1.0, "route", null) },
)

internal fun sampleDocument() = UserDataDocument(
    exportedAtUtcMs = 10_000,
    settings = ExportedSettings(ThemeMode.DARK, visualizerEnabled = true, visualizerFramesPerSecond = 60),
    playlists = listOf(
        ExportedPlaylist(
            "playlist-1", "Morning", 1, 2, 3,
            listOf(
                ExportedPlaylistEntry("entry-1", "variant-a", "Title A", "Artist"),
                ExportedPlaylistEntry("entry-2", "variant-b", "Title B", null),
            ),
        ),
        ExportedPlaylist("playlist-2", "Night", 4, 5, 0, listOf(ExportedPlaylistEntry("entry-3", "variant-a"))),
    ),
    history = ExportedHistory(0, listOf(event("event-1", "segment-1"), event("event-2", "segment-2", "segment-3"))),
    deviceProfiles = ExportedDeviceProfiles(
        components = listOf(
            ExportedComponent(
                "component-1", ComponentKind.DAC,
                evidence = listOf(manufacturerEvidence, measuredEvidence),
            ),
        ),
        profiles = listOf(
            ExportedProfile(
                "profile-1", "Desk", 5,
                components = listOf(ExportedProfileComponent("component-1", ComponentRole.DAC)),
                presets = listOf(
                    ExportedPreset(
                        "preset-1", "Convolution", 0,
                        AudioPresetSettings(dsp = DspSettings(convolutionEnabled = true)),
                        safeVolume = VolumeSettings(digitalGainDb = -20.0),
                    ),
                ),
            ),
        ),
    ),
)

internal fun emptyLocal() = LocalUserData(
    playlistIds = emptySet(), playlistNames = emptySet(), playlistEntryIds = emptySet(),
    variantIds = emptySet(), historyEventIds = emptySet(), historyDeletion = HistoryDeletion.NONE,
    componentIds = emptySet(), profileIds = emptySet(),
)

internal fun encodeUserData(document: UserDataDocument): String =
    ByteArrayOutputStream().also { UserDataCodec.encodeTo(document, it) }.toString(Charsets.UTF_8)

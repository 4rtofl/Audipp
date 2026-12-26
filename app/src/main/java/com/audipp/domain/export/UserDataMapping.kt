package com.audipp.domain.export

import com.audipp.domain.device.AudioPreset
import com.audipp.domain.device.DeviceComponent
import com.audipp.domain.device.DeviceProfile
import com.audipp.domain.device.ProfileComponent

fun ExportedComponent.toDomain() = DeviceComponent(
    kind, id, manufacturer, product, vendorId, productId, usbSerialHash, notes, evidence,
)

fun DeviceComponent.toExported() = ExportedComponent(
    id, kind, manufacturer, product, vendorId, productId, usbSerialHash, notes, evidence,
)

fun ExportedProfile.toDomain() = DeviceProfile(
    displayName = displayName,
    createdAtEpochMs = createdAtEpochMs,
    id = id,
    components = components.map { ProfileComponent(it.componentId, it.role) },
    presets = presets.map {
        AudioPreset(
            displayName = it.displayName,
            id = it.id,
            revision = it.revision,
            settings = it.settings,
            defaultVolume = it.defaultVolume,
            initialVolume = it.initialVolume,
            safeVolume = it.safeVolume,
            physicalGainNote = it.physicalGainNote,
        )
    },
)

/** `impulseResponseUri` は端末内の参照なので書き出さない。 */
fun DeviceProfile.toExported() = ExportedProfile(
    id = id,
    displayName = displayName,
    createdAtEpochMs = createdAtEpochMs,
    components = components.map { ExportedProfileComponent(it.componentId, it.role) },
    presets = presets.map {
        ExportedPreset(
            it.id, it.displayName, it.revision, it.settings,
            it.defaultVolume, it.initialVolume, it.safeVolume, it.physicalGainNote,
        )
    },
)

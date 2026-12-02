package com.audipp.data.export

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.audipp.data.db.LibraryBatch
import com.audipp.data.db.LibraryDatabase
import com.audipp.data.db.PlayEventEntity
import com.audipp.data.db.PlaySegmentEntity
import com.audipp.data.db.PlaylistEntry
import com.audipp.data.db.SourceEntity
import com.audipp.data.db.TrackEntity
import com.audipp.data.db.VariantEntity
import com.audipp.data.device.DeviceProfileDatabase
import com.audipp.data.device.DeviceProfileStore
import com.audipp.data.preferences.PreferenceStore
import com.audipp.domain.device.AudioPreset
import com.audipp.domain.device.AudioPresetSettings
import com.audipp.domain.device.ComponentKind
import com.audipp.domain.device.ComponentRole
import com.audipp.domain.device.DeviceComponent
import com.audipp.domain.device.DeviceProfile
import com.audipp.domain.device.DspSettings
import com.audipp.domain.device.ProfileComponent
import com.audipp.domain.export.manufacturerEvidence
import com.audipp.domain.export.measuredEvidence
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.ThemeMode
import com.audipp.domain.model.VariantId
import com.audipp.domain.model.VisualizerPreferences
import java.io.File
import kotlinx.coroutines.CoroutineScope

/** メモリ上の 3 つの保管先を持つ、端末 1 台分の試験用データ。 */
internal class UserDataDevice(
    val library: LibraryDatabase,
    val devices: DeviceProfileStore,
    val preferences: PreferenceStore,
) {
    fun store() = UserDataStore(library, devices, preferences, clock = { 77 })

    suspend fun seedLibrary() {
        library.libraryDao().save(
            LibraryBatch(
                sources = listOf(
                    SourceEntity("source", SourceKind.LOCAL, updatedAt = 1),
                    SourceEntity("provider-source", SourceKind.PROVIDER, "service", "item", updatedAt = 1),
                ),
                tracks = listOf(
                    TrackEntity("track", title = "Song", artistDisplay = "Band"),
                    TrackEntity("provider-track", title = "Provider Song", artistDisplay = "Provider Band"),
                ),
                variants = listOf("variant-a", "variant-b").map { VariantEntity(it, "track", "source") } +
                    VariantEntity("variant-provider", "provider-track", "provider-source"),
            ),
        )
    }

    suspend fun seedUserData() {
        seedLibrary()
        preferences.restore(ThemeMode.LIGHT, VisualizerPreferences(true, 15))
        val playlists = library.playlistDao()
        playlists.create("playlist", "Mix", 1)
        playlists.replaceEntries(
            "playlist", 0,
            listOf(
                PlaylistEntry("entry-a", VariantId("variant-a")),
                PlaylistEntry("entry-p", VariantId("variant-provider")),
                PlaylistEntry("entry-b", VariantId("variant-b")),
            ),
            2,
        )
        val history = library.playbackHistoryDao()
        fun event(id: String, kind: SourceKind) =
            PlayEventEntity(id, "session", "entry-$id", "track", "variant-a", "source", kind, "flac", 100, "UTC", 1_000)
        history.save(
            event("local", SourceKind.LOCAL).copy(endUtcMs = 900),
            PlaySegmentEntity("segment", "local", 100, "UTC", 700, 0, 700, 1.0, "route", null),
        )
        history.save(
            event("provider", SourceKind.PROVIDER),
            PlaySegmentEntity("provider-segment", "provider", 100, "UTC", 700, 0, 700, 1.0, null, null),
        )
        // 書き出さない試行: 再生中、壁時計の巻き戻り、未知のタイムゾーン。
        history.save(event("running", SourceKind.LOCAL), null)
        history.save(event("rewound", SourceKind.LOCAL).copy(endUtcMs = 50), null)
        history.save(event("zone", SourceKind.LOCAL).copy(endUtcMs = 900, timeZone = "Mars/Base"), null)
        devices.saveComponent(
            DeviceComponent(ComponentKind.DAC, "component", evidence = listOf(manufacturerEvidence, measuredEvidence)),
        )
        devices.saveProfile(
            DeviceProfile(
                "Desk", 5, "profile", listOf(ProfileComponent("component", ComponentRole.DAC)),
                listOf(
                    AudioPreset(
                        "Convolution", "preset", settings = AudioPresetSettings(dsp = DspSettings(convolutionEnabled = true)),
                        impulseResponseUri = "content://private/ir.wav",
                    ),
                ),
            ),
        )
    }
}

internal class UserDataDevices(
    private val context: Context,
    private val scope: CoroutineScope,
    private val newFolder: () -> File,
) {
    private val closers = mutableListOf<() -> Unit>()

    fun newDevice(): UserDataDevice {
        val library = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val devices = DeviceProfileStore(Room.inMemoryDatabaseBuilder(context, DeviceProfileDatabase::class.java).build())
        closers.add { library.close() }
        closers.add { devices.close() }
        return UserDataDevice(library, devices, newPreferences())
    }

    fun newDeviceProfileStore() = DeviceProfileStore(
        Room.inMemoryDatabaseBuilder(context, DeviceProfileDatabase::class.java).build(),
    ).also { store -> closers.add { store.close() } }

    fun newPreferences() = PreferenceStore(
        PreferenceDataStoreFactory.create(scope = scope) { File(newFolder(), "settings.preferences_pb") },
    )

    fun close() = closers.forEach { it() }
}

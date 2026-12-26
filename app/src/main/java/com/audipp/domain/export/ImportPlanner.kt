package com.audipp.domain.export

import com.audipp.domain.device.RegistryOrigin

/** 端末内の履歴削除の記録。ローカルでの削除世代は #131 で保存されるまで [NONE] になる。 */
data class HistoryDeletion(val generation: Long, val deletedEventIds: Set<String>) {
    companion object {
        val NONE = HistoryDeletion(0, emptySet())
    }
}

/** import の判定に使う、端末内にあるデータの識別子。 */
data class LocalUserData(
    val playlistIds: Set<String>,
    val playlistNames: Set<String>,
    val playlistEntryIds: Set<String>,
    val variantIds: Set<String>,
    val historyEventIds: Set<String>,
    val historyDeletion: HistoryDeletion,
    val componentIds: Set<String>,
    val profileIds: Set<String>,
)

/** 反映せずに読み飛ばした件数。理由ごとに分け、利用者へ事前に示す。 */
data class ImportSkipped(
    val playlistsExisting: Int = 0,
    val playlistsNameConflict: Int = 0,
    val playlistEntriesUnresolved: Int = 0,
    val playlistEntriesConflict: Int = 0,
    val historyDuplicate: Int = 0,
    val historyDeleted: Int = 0,
    val historyStaleGeneration: Int = 0,
    val profilesExisting: Int = 0,
    val componentsExisting: Int = 0,
    /** 他端末の観測・実測で、この端末の能力として信頼できないため戻さない証拠。 */
    val evidenceNeedsReassessment: Int = 0,
    /** IR ファイルの参照を持ち越さないため、畳み込みを無効にしたプリセット。 */
    val convolutionDisabled: Int = 0,
)

data class ImportPlan(
    val settings: ExportedSettings,
    val playlists: List<ExportedPlaylist>,
    val historyEvents: List<ExportedPlayEvent>,
    val components: List<ExportedComponent>,
    val profiles: List<ExportedProfile>,
    val skipped: ImportSkipped,
)

/**
 * 既存のデータを上書きしない追加だけの反映を計画する。ID が既にあるものは端末内を正とする。
 * 計画は書き込みを行わないので、プレビューにもそのまま使える。
 */
fun planImport(document: UserDataDocument, local: LocalUserData): ImportPlan {
    var skipped = ImportSkipped()

    val playlists = mutableListOf<ExportedPlaylist>()
    val usedEntryIds = local.playlistEntryIds.toMutableSet()
    for (playlist in document.playlists) {
        if (playlist.id in local.playlistIds) {
            skipped = skipped.copy(playlistsExisting = skipped.playlistsExisting + 1)
            continue
        }
        if (playlist.name in local.playlistNames) {
            skipped = skipped.copy(playlistsNameConflict = skipped.playlistsNameConflict + 1)
            continue
        }
        val entries = playlist.entries.filter { entry ->
            when {
                entry.variantId !in local.variantIds -> {
                    skipped = skipped.copy(playlistEntriesUnresolved = skipped.playlistEntriesUnresolved + 1)
                    false
                }
                !usedEntryIds.add(entry.entryId) -> {
                    skipped = skipped.copy(playlistEntriesConflict = skipped.playlistEntriesConflict + 1)
                    false
                }
                else -> true
            }
        }
        playlists += playlist.copy(entries = entries)
    }

    val deletion = local.historyDeletion
    val events = if (document.history.deletionGeneration < deletion.generation) {
        skipped = skipped.copy(historyStaleGeneration = document.history.events.size)
        emptyList()
    } else {
        document.history.events.filter { event ->
            when {
                event.id in deletion.deletedEventIds -> {
                    skipped = skipped.copy(historyDeleted = skipped.historyDeleted + 1)
                    false
                }
                event.id in local.historyEventIds -> {
                    skipped = skipped.copy(historyDuplicate = skipped.historyDuplicate + 1)
                    false
                }
                else -> true
            }
        }
    }

    val components = mutableListOf<ExportedComponent>()
    for (component in document.deviceProfiles.components) {
        if (component.id in local.componentIds) {
            skipped = skipped.copy(componentsExisting = skipped.componentsExisting + 1)
            continue
        }
        val trusted = component.evidence.filter {
            it.origin == RegistryOrigin.MANUFACTURER || it.origin == RegistryOrigin.USER_REPORT
        }
        skipped = skipped.copy(
            evidenceNeedsReassessment = skipped.evidenceNeedsReassessment + component.evidence.size - trusted.size,
        )
        components += component.copy(evidence = trusted)
    }

    val profiles = mutableListOf<ExportedProfile>()
    for (profile in document.deviceProfiles.profiles) {
        if (profile.id in local.profileIds) {
            skipped = skipped.copy(profilesExisting = skipped.profilesExisting + 1)
            continue
        }
        val presets = profile.presets.map { preset ->
            val dsp = preset.settings.dsp
            if (dsp?.convolutionEnabled != true) return@map preset
            skipped = skipped.copy(convolutionDisabled = skipped.convolutionDisabled + 1)
            preset.copy(settings = preset.settings.copy(dsp = dsp.copy(convolutionEnabled = false)))
        }
        profiles += profile.copy(presets = presets)
    }

    return ImportPlan(document.settings, playlists, events, components, profiles, skipped)
}

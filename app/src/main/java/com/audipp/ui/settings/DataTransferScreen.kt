package com.audipp.ui.settings

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.audipp.R
import com.audipp.data.db.libraryDatabase
import com.audipp.data.device.DeviceProfileStore
import com.audipp.data.export.ExportBundle
import com.audipp.data.export.UserDataStore
import com.audipp.data.preferences.preferenceStore
import com.audipp.domain.export.ImportPlan
import com.audipp.domain.export.ImportRejection
import com.audipp.ui.theme.AudippSpacing
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun DataTransferContent() {
    val context = LocalContext.current
    val devices = remember { DeviceProfileStore.open(context) }
    DisposableEffect(devices) { onDispose { devices.close() } }
    val controller = remember(devices) {
        DataTransferController(UserDataStore(context.libraryDatabase, devices, context.preferenceStore))
    }
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    val resolver = context.contentResolver

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        job = scope.launch {
            controller.export(
                open = { checkNotNull(resolver.openOutputStream(uri, "wt")) },
                // 途中までのファイルを残さない。消せなくても元の失敗の通知を優先する。
                discard = { runCatching { DocumentsContract.deleteDocument(resolver, uri) } },
            )
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        job = scope.launch { controller.read { checkNotNull(resolver.openInputStream(uri)) } }
    }

    Text(stringResource(R.string.data_transfer_intro))
    Column(verticalArrangement = Arrangement.spacedBy(AudippSpacing.small)) {
        val busy = state == DataTransferState.Working
        TextButton(enabled = !busy, onClick = { job = scope.launch { controller.prepareExport() } }) {
            Text(stringResource(R.string.data_transfer_export_review))
        }
        TextButton(enabled = !busy, onClick = { open.launch(arrayOf("*/*")) }) {
            Text(stringResource(R.string.data_transfer_import_choose))
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(AudippSpacing.small),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        when (val current = state) {
            DataTransferState.Idle -> Unit
            DataTransferState.Working -> {
                Text(stringResource(R.string.data_transfer_working))
                TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.data_transfer_cancel)) }
            }
            DataTransferState.Cancelled -> Text(stringResource(R.string.data_transfer_cancelled))
            is DataTransferState.ExportReady -> {
                ExportPreview(current.bundle)
                TextButton(onClick = {
                    create.launch("audipp-data-${LocalDate.now(ZoneId.systemDefault())}.json")
                }) { Text(stringResource(R.string.data_transfer_export_write)) }
            }
            DataTransferState.Exported -> Text(stringResource(R.string.data_transfer_exported))
            DataTransferState.ExportTooLarge -> Text(stringResource(R.string.data_transfer_export_too_large))
            DataTransferState.ExportFailed -> Text(stringResource(R.string.data_transfer_export_failed))
            is DataTransferState.ImportReady -> {
                ImportPreview(current.plan)
                TextButton(onClick = { job = scope.launch { controller.import() } }) {
                    Text(stringResource(R.string.data_transfer_import_apply))
                }
            }
            is DataTransferState.Imported -> {
                Text(stringResource(R.string.data_transfer_imported))
                ImportPreview(current.plan)
            }
            is DataTransferState.Rejected -> Text(stringResource(rejectionMessage(current.reason)))
            DataTransferState.ReadFailed -> Text(stringResource(R.string.data_transfer_read_failed))
            DataTransferState.ImportFailed -> Text(
                stringResource(R.string.data_transfer_import_failed), color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun ExportPreview(bundle: ExportBundle) {
    val document = bundle.document
    Text(
        stringResource(
            R.string.data_transfer_export_contents,
            document.playlists.size, document.history.events.size, document.deviceProfiles.profiles.size,
        ),
    )
    Text(stringResource(R.string.data_transfer_export_sensitive), color = MaterialTheme.colorScheme.error)
    Text(
        stringResource(
            R.string.data_transfer_export_excluded, bundle.excludedProviderEvents, bundle.excludedImpulseResponses,
        ),
    )
}

@Composable
private fun ImportPreview(plan: ImportPlan) {
    Text(
        stringResource(
            R.string.data_transfer_import_contents,
            plan.playlists.size, plan.playlists.sumOf { it.entries.size },
            plan.historyEvents.size, plan.profiles.size,
        ),
    )
    val skipped = plan.skipped
    Text(
        stringResource(
            R.string.data_transfer_import_skipped,
            skipped.playlistsExisting + skipped.playlistsNameConflict + skipped.playlistEntriesConflict +
                skipped.historyDuplicate + skipped.profilesExisting + skipped.componentsExisting,
            skipped.playlistEntriesUnresolved,
            skipped.historyDeleted + skipped.historyStaleGeneration,
            skipped.evidenceNeedsReassessment + skipped.convolutionDisabled,
        ),
    )
}

private fun rejectionMessage(reason: ImportRejection) = when (reason) {
    ImportRejection.TOO_LARGE -> R.string.data_transfer_rejected_too_large
    ImportRejection.UNSUPPORTED_VERSION -> R.string.data_transfer_rejected_version
    ImportRejection.NOT_USER_DATA -> R.string.data_transfer_rejected_other_file
    ImportRejection.CORRUPT, ImportRejection.INVALID_CONTENT -> R.string.data_transfer_rejected_damaged
}

package com.audipp.ui.settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.audipp.R
import com.audipp.data.export.ExportBundle
import com.audipp.domain.export.ImportPlan
import com.audipp.domain.export.ImportRejection
import com.audipp.ui.theme.AudippSpacing
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun DataTransferContent() {
    val activity = checkNotNull(LocalActivity.current) as ComponentActivity
    val model = ViewModelProvider(activity)[DataTransferViewModel::class.java]
    val state by model.state.collectAsStateWithLifecycle()
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) model.export(uri)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.read(uri)
    }

    Text(stringResource(R.string.data_transfer_intro))
    Column(verticalArrangement = Arrangement.spacedBy(AudippSpacing.small)) {
        val busy = state is DataTransferState.Working
        TextButton(enabled = !busy, onClick = model::prepareExport) {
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
            is DataTransferState.Working -> {
                Text(stringResource(R.string.data_transfer_working))
                if (current.cancellable) {
                    TextButton(onClick = model::cancel) { Text(stringResource(R.string.data_transfer_cancel)) }
                }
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
                TextButton(onClick = model::import) {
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
internal fun ExportPreview(bundle: ExportBundle) {
    val document = bundle.document
    Text(
        stringResource(
            R.string.data_transfer_export_contents,
            document.playlists.size, document.history.events.size, document.deviceProfiles.profiles.size,
            document.deviceProfiles.components.size,
        ),
    )
    Text(stringResource(R.string.data_transfer_export_sensitive), color = MaterialTheme.colorScheme.error)
    Text(
        stringResource(
            R.string.data_transfer_export_excluded,
            bundle.excludedProviderItems, bundle.excludedHistoryEvents, bundle.excludedImpulseResponses,
        ),
    )
}

@Composable
internal fun ImportPreview(plan: ImportPlan) {
    Text(
        stringResource(
            R.string.data_transfer_import_contents,
            plan.playlists.size, plan.playlists.sumOf { it.entries.size },
            plan.historyEvents.size, plan.profiles.size, plan.components.size,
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

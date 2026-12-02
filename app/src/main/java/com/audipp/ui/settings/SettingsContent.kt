package com.audipp.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.audipp.R
import com.audipp.ui.NavigationPage
import com.audipp.ui.theme.AudippSpacing

@Composable
internal fun SettingsContent(androidVersion: String, open: (NavigationPage) -> Unit) {
    SettingsSection(R.string.settings_general) {
        for (page in listOf(
            NavigationPage.APPEARANCE, NavigationPage.HELP, NavigationPage.DATA_HANDLING,
            NavigationPage.DATA_TRANSFER, NavigationPage.LICENSES,
        )) {
            TextButton(onClick = { open(page) }) { Text(stringResource(page.label)) }
        }
    }
    SettingsSection(R.string.settings_advanced) {
        TextButton(onClick = { open(NavigationPage.UPNP) }) {
            Text(stringResource(R.string.upnp_output))
        }
    }
    Text(androidVersion, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun HelpContent() {
    SettingsSection(R.string.settings_help_volume) {
        Text(stringResource(R.string.settings_help_volume_body))
    }
    SettingsSection(R.string.settings_help_confirmation) {
        Text(stringResource(R.string.settings_help_confirmation_body))
    }
    SettingsSection(R.string.settings_help_evidence) {
        Text(stringResource(R.string.settings_help_source_body))
        Text(stringResource(R.string.settings_help_route_body))
    }
}

@Composable
internal fun DataHandlingContent() {
    SettingsSection(R.string.settings_data_on_device) {
        Text(stringResource(R.string.settings_data_library_body))
        Text(stringResource(R.string.settings_data_settings_body))
    }
    SettingsSection(R.string.settings_data_outside_app) {
        Text(stringResource(R.string.settings_data_upnp_body))
        Text(stringResource(R.string.settings_data_media_body))
    }
}

@Composable
private fun SettingsSection(@StringRes title: Int, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(AudippSpacing.small)) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        content()
    }
}

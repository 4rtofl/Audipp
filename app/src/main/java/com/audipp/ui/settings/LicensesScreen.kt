package com.audipp.ui.settings

import android.content.pm.ApplicationInfo
import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.audipp.R
import com.audipp.ui.theme.AudippSpacing
import java.io.BufferedReader
import java.io.IOException

@Composable
internal fun LicensesScreen() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val includeDebug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    var retry by remember { mutableIntStateOf(0) }
    val dependencies = remember(resources, includeDebug, retry) {
        readDependencyLicenses(includeDebug) {
            resources.openRawResource(R.raw.dependency_licenses).bufferedReader()
        }
    }

    LazyColumn(
        modifier = Modifier.widthIn(max = AudippSpacing.contentMaxWidth).fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = AudippSpacing.extraLarge, vertical = AudippSpacing.screenVertical),
        verticalArrangement = Arrangement.spacedBy(AudippSpacing.large),
    ) {
        item {
            Text(
                stringResource(R.string.settings_licenses),
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.semantics { heading() },
            )
        }
        item {
            Text(stringResource(
                R.string.settings_license_entry,
                stringResource(R.string.app_name),
                stringResource(R.string.settings_license_audipp),
            ))
        }
        when {
            dependencies == null -> item {
                Text(stringResource(R.string.settings_licenses_failed), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text(stringResource(R.string.retry)) }
            }
            dependencies.isEmpty() -> item {
                Text(stringResource(R.string.settings_licenses_empty))
            }
            else -> items(dependencies, key = { it.name }) { dependency ->
                Text(stringResource(R.string.settings_license_entry, dependency.name, dependency.license))
            }
        }
    }
}

internal data class DependencyLicense(val name: String, val license: String)

internal fun readDependencyLicenses(
    includeDebug: Boolean,
    openCatalog: () -> BufferedReader,
): List<DependencyLicense>? = try {
    openCatalog().useLines { lines ->
        val dependencies = mutableListOf<DependencyLicense>()
        for (line in lines.filter(String::isNotBlank)) {
            val fields = line.split('\t')
            if (fields.size != 3) return@useLines null
            val (name, license, scope) = fields
            if (name.isBlank() || license.isBlank() || (scope != "all" && scope != "debug")) return@useLines null
            if (scope == "all" || includeDebug) dependencies.add(DependencyLicense(name, license))
        }
        dependencies
    }
} catch (_: IOException) {
    null
} catch (_: Resources.NotFoundException) {
    null
}

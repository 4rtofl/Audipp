package com.audipp.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.audipp.R
import com.audipp.data.preferences.CustomTheme
import com.audipp.data.preferences.CustomThemes
import com.audipp.data.preferences.ThemeColors
import com.audipp.ui.theme.AudippSpacing
import com.audipp.ui.theme.resolveThemePalette

@Composable
internal fun CustomThemeSettings(
    saved: CustomThemes?,
    enabled: Boolean,
    onChange: ((CustomThemes) -> CustomThemes) -> Unit,
) {
    var editor by rememberSaveable { mutableStateOf<Int?>(null) }
    var confirmingDelete by rememberSaveable { mutableStateOf<Int?>(null) }
    Text(stringResource(R.string.custom_theme_title), style = MaterialTheme.typography.titleLarge)
    if (saved == null) {
        Text(
            stringResource(R.string.custom_theme_unreadable),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    } else if (saved.active?.hasContrastWarning() == true) {
        ContrastWarning()
    }
    val themes = saved?.themes.orEmpty()
    Column(Modifier.selectableGroup()) {
        for (id in listOf(null) + themes.keys.sorted()) {
            val selected = saved != null && saved.selected == id
            Row(
                Modifier.fillMaxWidth().heightIn(min = AudippSpacing.minimumTouchTarget)
                    .selectable(selected, enabled = enabled, role = Role.RadioButton) {
                        editor = null
                        confirmingDelete = null
                        onChange { it.select(id) }
                    },
                horizontalArrangement = Arrangement.spacedBy(AudippSpacing.medium),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selected,
                    onClick = null,
                    enabled = enabled,
                    colors = RadioButtonDefaults.colors(unselectedColor = MaterialTheme.colorScheme.outline),
                )
                Text(
                    if (id == null) stringResource(R.string.custom_theme_default)
                    else stringResource(R.string.custom_theme_number, id),
                )
            }
        }
    }
    TextButton(onClick = { editor = 0; confirmingDelete = null }, enabled = enabled) {
        Text(stringResource(R.string.custom_theme_create))
    }
    saved?.selected?.let { id ->
        TextButton(onClick = { editor = id; confirmingDelete = null }, enabled = enabled) {
            Text(stringResource(R.string.custom_theme_edit))
        }
        if (confirmingDelete == id) {
            Text(stringResource(R.string.custom_theme_delete_confirm, id))
            TextButton(enabled = enabled, onClick = {
                confirmingDelete = null
                onChange { it.remove(id) }
            }) { Text(stringResource(R.string.custom_theme_delete)) }
            TextButton(onClick = { confirmingDelete = null }) { Text(stringResource(R.string.custom_theme_cancel)) }
        } else {
            TextButton(onClick = { confirmingDelete = id; editor = null }, enabled = enabled) {
                Text(stringResource(R.string.custom_theme_delete))
            }
        }
    }
    editor?.let { id ->
        key(id) {
            CustomThemeEditor(themes[id] ?: CustomTheme(), enabled, { editor = null }) { theme ->
                editor = null
                onChange { it.save(id.takeUnless { it == 0 }, theme) }
            }
        }
    }
}

@Composable
private fun CustomThemeEditor(
    initial: CustomTheme,
    enabled: Boolean,
    onCancel: () -> Unit,
    onSave: (CustomTheme) -> Unit,
) {
    val initialColors = listOf(initial.light, initial.dark).flatMap { listOf(it.accent, it.background, it.text) }
    val fields = initialColors.map { color ->
        rememberSaveable { mutableStateOf(color?.toString(16)?.padStart(6, '0').orEmpty()) }
    }
    val parsed = fields.map { parseThemeRgb(it.value) }
    val valid = fields.indices.map { fields[it].value.isBlank() || parsed[it] != null }
    val theme = if (valid.all { it }) CustomTheme(
        light = ThemeColors(parsed[0], parsed[1], parsed[2]),
        dark = ThemeColors(parsed[3], parsed[4], parsed[5]),
    ) else null

    Text(stringResource(R.string.custom_theme_rgb_hint))
    val labels = listOf(R.string.custom_theme_accent, R.string.custom_theme_background, R.string.custom_theme_text)
    for (index in fields.indices) {
        val mode = stringResource(if (index < labels.size) R.string.theme_light else R.string.theme_dark)
        if (index % labels.size == 0) {
            Text(mode, style = MaterialTheme.typography.titleMedium)
        }
        val colorLabel = stringResource(labels[index % labels.size])
        val error = !valid[index]
        OutlinedTextField(
            value = fields[index].value,
            onValueChange = { fields[index].value = it },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            label = { Text(stringResource(R.string.custom_theme_mode_color, mode, colorLabel)) },
            supportingText = if (error) {
                { Text(stringResource(R.string.custom_theme_rgb_error)) }
            } else {
                null
            },
            isError = error,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
    }
    if (theme?.hasContrastWarning() == true) ContrastWarning()
    TextButton(enabled = enabled && theme != null, onClick = { theme?.let(onSave) }) {
        Text(stringResource(R.string.custom_theme_save))
    }
    TextButton(onClick = onCancel) { Text(stringResource(R.string.custom_theme_cancel)) }
}

private val rgbPattern = Regex("#?[0-9a-fA-F]{6}")

internal fun parseThemeRgb(input: String): Int? =
    input.trim().takeIf(rgbPattern::matches)?.removePrefix("#")?.toInt(16)

private fun CustomTheme.hasContrastWarning() =
    resolveThemePalette(false, light).contrastWarning || resolveThemePalette(true, dark).contrastWarning

@Composable
private fun ContrastWarning() {
    Text(
        stringResource(R.string.custom_theme_contrast_warning),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

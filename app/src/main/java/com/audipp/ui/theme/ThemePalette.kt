package com.audipp.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import com.audipp.data.preferences.ThemeColors

internal data class ThemePalette(val colors: ColorScheme, val contrastWarning: Boolean = false)

internal fun resolveThemePalette(dark: Boolean, tokens: ThemeColors?, artwork: Color? = null): ThemePalette {
    val base = if (dark) AudippDarkColors else AudippLightColors
    if (tokens == null) {
        return ThemePalette(base.withAccent(artwork?.let { artworkAccent(it, base) } ?: base.primary))
    }

    val background = tokens.background?.asOpaqueColor() ?: base.background
    val text = tokens.text?.asOpaqueColor()
    val custom = base.copy(
        background = background,
        onBackground = text ?: base.onBackground,
        onSurface = text ?: base.onSurface,
        onSurfaceVariant = text ?: base.onSurfaceVariant,
    )
    val accent = tokens.accent?.asOpaqueColor() ?: base.primary
    val colors = custom.withAccent(accent)
    val readable = contrast(colors.onBackground, background) >= 4.5 &&
        contrast(colors.onSurface, background) >= 4.5 &&
        contrast(colors.onSurfaceVariant, background) >= 4.5 &&
        contrast(colors.onPrimary, accent) >= 4.5 &&
        colors.textSurfaces().all { surface ->
            contrast(colors.onSurface, surface) >= 4.5 &&
                contrast(colors.onSurfaceVariant, surface) >= 4.5 &&
                contrast(accent, surface) >= 4.5 &&
                contrast(colors.outline, surface) >= 3.0
        }
    if (!readable) return ThemePalette(base, contrastWarning = true)
    return ThemePalette(
        if (tokens.accent == null && artwork != null) colors.withAccent(artworkAccent(artwork, colors))
        else colors,
    )
}

private fun Int.asOpaqueColor() = Color(this or 0xff000000.toInt())

private fun ColorScheme.textSurfaces() = listOf(background, surface, surfaceContainer, surfaceContainerHigh, surfaceVariant)

private fun ColorScheme.withAccent(accent: Color): ColorScheme {
    if (accent == primary) return this
    val foreground = if (contrast(Color.Black, accent) >= contrast(Color.White, accent)) Color.Black else Color.White
    return copy(primary = accent, onPrimary = foreground)
}

private fun artworkAccent(artwork: Color, colors: ColorScheme): Color {
    val surfaces = colors.textSurfaces()
    // 色相を残せる最初の段階で止め、各配色の前景色へ個別に近づける。
    for (step in 0..10) {
        val candidate = lerp(artwork, colors.onSurface, step / 10f)
        if (surfaces.all { contrast(candidate, it) >= 4.5 }) return candidate
    }
    return colors.primary
}

private fun contrast(first: Color, second: Color): Double {
    val a = first.luminance()
    val b = second.luminance()
    return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
}

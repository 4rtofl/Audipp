package com.audipp.data.preferences

import kotlinx.serialization.Serializable

@Serializable
internal data class ThemeColors(
    val accent: Int? = null,
    val background: Int? = null,
    val text: Int? = null,
) {
    init {
        require(listOf(accent, background, text).all { it == null || it in 0..0xffffff })
    }
}

@Serializable
internal data class CustomTheme(
    val light: ThemeColors = ThemeColors(),
    val dark: ThemeColors = ThemeColors(),
)

@Serializable
internal data class CustomThemes(
    val version: Int,
    val themes: Map<Int, CustomTheme> = emptyMap(),
    val selected: Int? = null,
) {
    init {
        require(themes.keys.all { it > 0 })
        require(selected == null || selected in themes)
    }

    val active get() = themes[selected]

    fun save(id: Int?, theme: CustomTheme): CustomThemes {
        val target = id ?: ((themes.keys.maxOrNull() ?: 0) + 1)
        return copy(themes = themes + (target to theme), selected = target)
    }

    fun select(id: Int?) = copy(selected = id)

    fun remove(id: Int) = copy(themes = themes - id, selected = selected?.takeUnless { it == id })
}

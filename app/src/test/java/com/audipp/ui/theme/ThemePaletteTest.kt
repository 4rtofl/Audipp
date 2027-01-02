package com.audipp.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.audipp.data.preferences.ThemeColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePaletteTest {
    @Test
    fun 暗い画像と明るい画像と高彩度とモノクロと画像なしを両配色で確認する() {
        val fixtures = listOf(0xff151020, 0xfffff7da, 0xffec1248, 0xff888888, null)
        for (dark in listOf(false, true)) {
            val base = if (dark) AudippDarkColors else AudippLightColors
            for (fixture in fixtures) {
                val sample = fixture?.let { sampleArtworkColor(32, 32) { _, _ -> it.toInt() } }
                val palette = resolveThemePalette(dark, null, sample)
                val colors = palette.colors
                assertFalse(palette.contrastWarning)
                assertEquals(base.background, colors.background)
                assertEquals(base.onBackground, colors.onBackground)
                assertEquals(base.onSurface, colors.onSurface)
                if (fixture == null) assertEquals(base.primary, colors.primary)
                else assertNotEquals(base.primary, colors.primary)
                for (surface in listOf(colors.background, colors.surface, colors.surfaceContainer, colors.surfaceContainerHigh)) {
                    assertContrast(colors.primary, surface)
                }
                assertContrast(colors.onPrimary, colors.primary)
            }
        }
    }

    @Test
    fun 明示した色を優先し空欄のアクセントへ画像色を使う() {
        val art = Color.Red
        for (dark in listOf(false, true)) {
            val tokens = if (dark) ThemeColors(0xaaffbb, 0x101020, 0xffffff)
                else ThemeColors(0x104010, 0xfffaff, 0x101010)
            val palette = resolveThemePalette(dark, tokens, art)
            assertFalse(palette.contrastWarning)
            val colors = palette.colors
            assertEquals(Color(tokens.accent!! or 0xff000000.toInt()), colors.primary)
            assertEquals(Color(tokens.background!! or 0xff000000.toInt()), colors.background)
            assertEquals(Color(tokens.text!! or 0xff000000.toInt()), colors.onBackground)
            val automatic = resolveThemePalette(dark, tokens.copy(accent = null), art)
            assertFalse(automatic.contrastWarning)
            assertNotEquals(colors.primary, automatic.colors.primary)
            assertEquals(colors.background, automatic.colors.background)
            assertEquals(colors.onBackground, automatic.colors.onBackground)
        }
    }

    @Test
    fun 読めない色には警告を付けて既定の配色で表示する() {
        for (dark in listOf(false, true)) {
            val base = if (dark) AudippDarkColors else AudippLightColors
            val unreadable = resolveThemePalette(dark, ThemeColors(0x777777, 0x777777, 0x777777))
            assertTrue(unreadable.contrastWarning)
            assertEquals(base, unreadable.colors)
            assertFalse(resolveThemePalette(dark, null).contrastWarning)
        }
    }

    @Test
    fun アクセントが空欄でもジャケットの有無で警告と退避先が変わらない() {
        val tokens = ThemeColors(background = 0xbcbcbc, text = 0)
        for (artwork in listOf(null, Color.Black, Color.White, Color.Red)) {
            val palette = resolveThemePalette(dark = false, tokens = tokens, artwork = artwork)
            assertTrue(palette.contrastWarning)
            assertEquals(AudippLightColors, palette.colors)
        }
    }

    @Test
    fun 透過画素を除いて最大二百五十六画素を読む() {
        var calls = 0
        val sampled = sampleArtworkColor(2048, 2048) { x, _ ->
            calls++
            if (x < 1024) 0x00ffffff else 0xff123456.toInt()
        }
        assertEquals(256, calls)
        assertEquals(Color(0xff123456), sampled)
        assertNull(sampleArtworkColor(1, 1) { _, _ -> 0x00ffffff })
    }

    private fun assertContrast(first: Color, second: Color) {
        val a = first.luminance()
        val b = second.luminance()
        assertTrue((maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05) >= 4.5)
    }
}

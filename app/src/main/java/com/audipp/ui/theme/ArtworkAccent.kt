package com.audipp.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import com.audipp.data.local.Artwork
import com.audipp.domain.model.VariantId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberArtworkAccent(variantId: VariantId?, load: suspend (VariantId, Int) -> Artwork): Color? {
    if (variantId == null) return null
    // 曲が変わった構成では、前の曲の結果を表示するフレームを作らない。
    return key(variantId) {
        produceState<Color?>(null) {
            val artwork = load(variantId, 64) as? Artwork.Image ?: return@produceState
            val bitmap = artwork.bitmap
            value = withContext(Dispatchers.Default) {
                sampleArtworkColor(bitmap.width, bitmap.height, bitmap::getPixel)
            }
        }.value
    }
}

internal fun sampleArtworkColor(width: Int, height: Int, pixel: (Int, Int) -> Int): Color? {
    val columns = minOf(16, width)
    val rows = minOf(16, height)
    var count = 0
    var red = 0
    var green = 0
    var blue = 0
    for (y in 0 until rows) {
        for (x in 0 until columns) {
            val argb = pixel((2 * x + 1) * width / (2 * columns), (2 * y + 1) * height / (2 * rows))
            if (argb ushr 24 != 255) continue
            count++
            red += argb shr 16 and 255
            green += argb shr 8 and 255
            blue += argb and 255
        }
    }
    return if (count == 0) null else Color(red / count, green / count, blue / count)
}

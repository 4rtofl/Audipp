package com.audipp.data.export

import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.UserDataDocument
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class ExportOutcome { WRITTEN, TOO_LARGE }

private const val CHUNK_BYTES = 64 * 1024

/**
 * 書き出し先に全体を書く。失敗・取消・上限超過では、作られたばかりの出力先を [discard] で消し、
 * 途中までのファイルを正本のように残さない。
 */
suspend fun writeUserData(
    document: UserDataDocument,
    open: () -> OutputStream,
    discard: () -> Unit,
): ExportOutcome {
    try {
        val bytes = UserDataCodec.encode(document).toByteArray(Charsets.UTF_8)
        if (bytes.size > UserDataCodec.MAX_BYTES) {
            discard()
            return ExportOutcome.TOO_LARGE
        }
        open().use { output ->
            for (offset in bytes.indices step CHUNK_BYTES) {
                currentCoroutineContext().ensureActive()
                output.write(bytes, offset, minOf(CHUNK_BYTES, bytes.size - offset))
            }
        }
        currentCoroutineContext().ensureActive()
        return ExportOutcome.WRITTEN
    } catch (error: Exception) {
        // 取消（CancellationException）もここで受け、消してから投げ直す。
        discard()
        throw error
    }
}

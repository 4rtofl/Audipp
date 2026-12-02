package com.audipp.data.export

import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.UserDataDocument
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

enum class ExportOutcome { WRITTEN, TOO_LARGE }

private const val BUFFER_BYTES = 64 * 1024

private class ExportTooLarge : IOException()

/** 書き込みのたびに取消と上限を確かめる。文字列に組み立てず、上限を超えた時点で止める。 */
private class BoundedOutput(private val target: OutputStream, private val job: Job) : OutputStream() {
    private var written = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        job.ensureActive()
        written += len
        if (written > UserDataCodec.MAX_BYTES) throw ExportTooLarge()
        target.write(b, off, len)
    }

    override fun flush() = target.flush()
}

/**
 * 書き出し先へ書く。失敗・取消・上限超過では、作られたばかりの出力先を [discard] で消し、
 * 途中までのファイルを正本のように残さない。
 */
suspend fun writeUserData(
    document: UserDataDocument,
    open: () -> OutputStream,
    discard: () -> Unit,
): ExportOutcome {
    val job = currentCoroutineContext().job
    try {
        open().buffered(BUFFER_BYTES).use { output ->
            UserDataCodec.encodeTo(document, BoundedOutput(output, job))
        }
        job.ensureActive()
        return ExportOutcome.WRITTEN
    } catch (_: ExportTooLarge) {
        discard()
        return ExportOutcome.TOO_LARGE
    } catch (error: Exception) {
        // 取消（CancellationException）もここで受け、消してから投げ直す。
        discard()
        throw error
    }
}

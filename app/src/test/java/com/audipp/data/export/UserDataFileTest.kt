package com.audipp.data.export

import com.audipp.domain.export.UserDataCodec
import com.audipp.domain.export.UserDataDecoding
import com.audipp.domain.export.ExportedPlaylist
import com.audipp.domain.export.encodeUserData
import com.audipp.domain.export.sampleDocument
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UserDataFileTest {
    @Test
    fun theWrittenFileIsTheDocumentThatWasPreviewed() = runBlocking {
        val output = ByteArrayOutputStream()
        var discarded = false
        val outcome = writeUserData(sampleDocument(), { output }, { discarded = true })
        assertEquals(ExportOutcome.WRITTEN, outcome)
        assertFalse(discarded)
        assertEquals(UserDataDecoding.Accepted(sampleDocument()), UserDataCodec.decode(output.toByteArray()))
    }

    @Test
    fun aWriteFailureDeletesTheHalfWrittenFileAndReportsTheError() = runBlocking {
        var discarded = 0
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("disk full")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("disk full")
        }
        assertThrows(IOException::class.java) {
            runBlocking { writeUserData(sampleDocument(), { failing }, { discarded++ }) }
        }
        assertEquals(1, discarded)
    }

    @Test(timeout = 20000)
    fun cancellingTheExportDeletesTheOutputAndStopsWriting() = runBlocking {
        val bigDocument = sampleDocument().copy(
            playlists = List(40_000) { ExportedPlaylist("playlist-$it", "Name $it", 1, 1, 0, emptyList()) },
        )
        val firstChunk = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val written = ByteArrayOutputStream()
        val discarded = AtomicInteger()
        val sink = object : OutputStream() {
            override fun write(b: Int) = written.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                written.write(b, off, len)
                firstChunk.countDown()
                resume.await()
            }
        }
        val job = async(Dispatchers.IO) { writeUserData(bigDocument, { sink }, { discarded.incrementAndGet() }) }
        assertTrue(firstChunk.await(10, TimeUnit.SECONDS))
        job.cancel()
        resume.countDown()
        assertThrows(CancellationException::class.java) { runBlocking { job.await() } }
        assertEquals(1, discarded.get())
        assertTrue(written.size() < encodeUserData(bigDocument).length)
    }

    @Test
    fun aDocumentOverTheImportLimitIsNotWritten() = runBlocking {
        val oversized = sampleDocument().let {
            it.copy(playlists = listOf(ExportedPlaylist("p", "x".repeat(UserDataCodec.MAX_BYTES + 1), 1, 1, 0, emptyList())))
        }
        val output = ByteArrayOutputStream()
        var discarded = false
        val outcome = writeUserData(oversized, { output }, { discarded = true })
        assertEquals(ExportOutcome.TOO_LARGE, outcome)
        assertTrue(discarded)
        // 上限を超えた分は書かない。
        assertTrue(output.size() <= UserDataCodec.MAX_BYTES)
    }
}

package com.audipp.domain.export

import com.audipp.domain.model.SourceKind
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserDataCodecTest {
    private fun decode(text: String) = UserDataCodec.decode(text.toByteArray())

    private fun decode(document: UserDataDocument) = decode(UserDataCodec.encode(document))

    private fun assertRejected(reason: ImportRejection, result: UserDataDecoding) =
        assertEquals(UserDataDecoding.Rejected(reason), result)

    @Test
    fun aDocumentSurvivesAnExportAndImportRoundTrip() {
        val document = sampleDocument()
        assertEquals(UserDataDecoding.Accepted(document), decode(document))
    }

    @Test
    fun theOutputIsReadableTextWithItsSchemaVersionAndNoLocalReferences() {
        val text = UserDataCodec.encode(sampleDocument())
        assertTrue(text.lines().size > 50)
        assertTrue(text.contains("\"format\": \"audipp-user-data\""))
        assertTrue(text.contains("\"schemaVersion\": 1"))
        assertTrue(text.contains("\"title\": \"Title A\""))
        for (forbidden in listOf("Uri", "uri", "content:", "file:", "token", "password", "secret")) {
            assertFalse(forbidden, text.contains(forbidden))
        }
    }

    @Test
    fun anUnknownOrMissingVersionIsRejectedBeforeTheBodyIsRead() {
        val newer = """{"format":"audipp-user-data","schemaVersion":2,"somethingNew":[1,2]}"""
        assertRejected(ImportRejection.UNSUPPORTED_VERSION, decode(newer))
        assertRejected(ImportRejection.UNSUPPORTED_VERSION, decode(newer.replace("2", "0")))
        assertRejected(ImportRejection.CORRUPT, decode("""{"format":"audipp-user-data"}"""))
        assertRejected(ImportRejection.INVALID_CONTENT, decode("""{"format":"audipp-user-data","schemaVersion":"1"}"""))
    }

    @Test
    fun otherFilesAndBrokenBytesAreRejected() {
        assertRejected(ImportRejection.NOT_USER_DATA, decode("""{"schemaVersion":1}"""))
        assertRejected(ImportRejection.NOT_USER_DATA, decode("""{"format":"other","schemaVersion":1}"""))
        assertRejected(ImportRejection.NOT_USER_DATA, decode("[1,2,3]"))
        assertRejected(ImportRejection.CORRUPT, decode(""))
        assertRejected(ImportRejection.CORRUPT, decode("""{"format":"audipp-user-data","schem"""))
        assertRejected(ImportRejection.CORRUPT, UserDataCodec.decode(byteArrayOf(0x7b, 0xc3.toByte(), 0x28, 0x7d)))
        val truncated = UserDataCodec.encode(sampleDocument()).dropLast(40)
        assertRejected(ImportRejection.CORRUPT, decode(truncated))
    }

    @Test
    fun anOversizedInputIsRejectedWithoutReadingItAll() {
        var served = 0L
        val endless = object : InputStream() {
            override fun read() = error("Bulk reads only")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                served += length
                buffer.fill('x'.code.toByte(), offset, offset + length)
                return length
            }
        }
        assertRejected(ImportRejection.TOO_LARGE, UserDataCodec.decode(endless))
        assertTrue(served <= UserDataCodec.MAX_BYTES + 8192L)
        assertRejected(ImportRejection.TOO_LARGE, UserDataCodec.decode(ByteArray(UserDataCodec.MAX_BYTES + 1)))
    }

    @Test
    fun wrongTypesAndUnknownKeysAreInvalidContent() {
        val text = UserDataCodec.encode(sampleDocument())
        assertRejected(ImportRejection.INVALID_CONTENT, decode(text.replace("\"revision\": 3", "\"revision\": \"three\"")))
        assertRejected(ImportRejection.INVALID_CONTENT, decode(text.replace("\"theme\": \"DARK\"", "\"theme\": \"RED\"")))
        assertRejected(ImportRejection.INVALID_CONTENT, decode(text.replace("\"playlists\"", "\"extra\": 1, \"playlists\"")))
        assertRejected(ImportRejection.INVALID_CONTENT, decode(text.replace("\"history\"", "\"nothing\"")))
    }

    @Test
    fun brokenReferencesAndDuplicatesAreInvalidContent() {
        val document = sampleDocument()
        val playlist = document.playlists.first()
        val profile = document.deviceProfiles.profiles.first()
        val event = document.history.events.first()
        val invalid = listOf(
            "duplicate playlist id" to document.copy(playlists = listOf(playlist, playlist.copy(name = "Other"))),
            "duplicate playlist name" to document.copy(playlists = listOf(playlist, playlist.copy(id = "other"))),
            "entry reused across playlists" to document.copy(
                playlists = listOf(playlist, playlist.copy(id = "other", name = "Other")),
            ),
            "untrimmed name" to document.copy(playlists = listOf(playlist.copy(name = " Morning"))),
            "blank variant" to document.copy(
                playlists = listOf(playlist.copy(entries = listOf(playlist.entries.first().copy(variantId = " ")))),
            ),
            "profile references a missing component" to document.copy(
                deviceProfiles = document.deviceProfiles.copy(
                    profiles = listOf(profile.copy(components = listOf(ExportedProfileComponent("missing", profile.components.first().role)))),
                ),
            ),
            "duplicate event id" to document.copy(history = document.history.copy(events = listOf(event, event))),
            "segment id reused" to document.copy(
                history = document.history.copy(
                    events = listOf(event, event.copy(id = "other", entryId = "x")),
                ),
            ),
            "provider history" to document.copy(
                history = document.history.copy(events = listOf(event.copy(sourceKind = SourceKind.PROVIDER))),
            ),
            "unknown time zone" to document.copy(
                history = document.history.copy(events = listOf(event.copy(timeZone = "Mars/Base"))),
            ),
            "played time differs from its segments" to document.copy(
                history = document.history.copy(events = listOf(event.copy(playedMs = 5))),
            ),
            "qualification differs from the rule" to document.copy(
                history = document.history.copy(events = listOf(event.copy(qualified = false))),
            ),
            "ends before it starts" to document.copy(
                history = document.history.copy(events = listOf(event.copy(endUtcMs = 1))),
            ),
            "negative generation" to document.copy(history = document.history.copy(deletionGeneration = -1)),
            "unsupported frame rate" to document.copy(
                settings = document.settings.copy(visualizerFramesPerSecond = 45),
            ),
            "negative export time" to document.copy(exportedAtUtcMs = -1),
        )
        for ((name, candidate) in invalid) {
            assertEquals(name, UserDataDecoding.Rejected(ImportRejection.INVALID_CONTENT), decode(candidate))
        }
    }
}

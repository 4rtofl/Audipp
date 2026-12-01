package com.audipp.data.local

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioContainerTest {
    @Test
    fun waveDistinguishesValidBitsStorageWidthAndFloat() {
        val packed = read(wave(encoding = 1, storage = 24, valid = 20), "sample.wAv")
        assertEquals(AudioContainer.WAVE, packed.container)
        assertEquals(20, packed.format.bitDepth)
        assertEquals(24, packed.pcm?.storageBits)
        assertEquals(false, packed.pcm?.floatingPoint)
        assertEquals(48_000, packed.format.sampleRateHz)
        assertEquals(2, packed.format.channelCount)
        assertEquals(1L, packed.durationMs)

        val floating = read(wave(encoding = 3, storage = 32, valid = 32))
        assertNull(floating.format.bitDepth)
        assertEquals(PcmLayout(32, true), floating.pcm)
        assertEquals("audio/x-wav-float", floating.format.codec)

        assertNull(read(wave(encoding = 1, storage = 24, valid = 0)).format.bitDepth)
        assertRejected(wave(encoding = 1, storage = 24, valid = 25), AudioProbeProblem.MALFORMED)
    }

    @Test
    fun waveReadsInfoBeforeAndAfterDataWithoutReadingPcm() {
        val info = riffChunk("LIST", ascii("INFO") +
            riffChunk("IART", ascii("Audipp Test\u0000")) +
            riffChunk("INAM", ascii("05 Long WAV 24bit\u0000")) +
            riffChunk("IPRD", "実機確認 B\u0000".toByteArray()) +
            riffChunk("IPRT", ascii("2\u0000")) +
            riffChunk("ISFT", ascii("ffmpeg\u0000")))
        for (afterData in listOf(false, true)) {
            val wave = waveWithList(info, afterData)
            val pcmStart = 68 + if (afterData) 0 else info.size
            val result = probeAudioContainer(wave.size.toLong(), "track.wav") { offset, count ->
                assertTrue(offset + count <= pcmStart || offset >= pcmStart + 288)
                wave.copyOfRange(offset.toInt(), offset.toInt() + count)
            } as AudioProbeResult.Identified
            assertEquals(AudioTags(
                title = "05 Long WAV 24bit", artist = "Audipp Test", album = "実機確認 B", track = 2,
            ), result.waveInfo)
        }
    }

    @Test
    fun waveSkipsInvalidUtf8AndOversizedTagsAndReadsItrk() {
        val info = riffChunk("LIST", ascii("INFO") +
            riffChunk("INAM", byteArrayOf(0xc3.toByte(), 0)) +
            riffChunk("IPRD", ByteArray(16_386)) +
            riffChunk("IART", ascii("a".repeat(4097))) +
            riffChunk("IPRT", ascii("0\u0000")) +
            riffChunk("ITRK", ascii("3/12\u0000")))
        assertEquals(AudioTags(artist = "a".repeat(4096), track = 3), read(waveWithList(info)).waveInfo)
    }

    @Test
    fun waveKeepsReadableInfoWhenAChildIsBroken() {
        val prefix = ascii("INFO") + riffChunk("IART", ascii("Audipp Test\u0000"))
        val badChildren = listOf(
            ascii("INAM") + le32(-1),
            ascii("INAM") + le32(2) + ascii("a"),
            ascii("INA"),
        )
        for (child in badChildren) {
            val result = read(waveWithList(riffChunk("LIST", prefix + child)))
            assertEquals(AudioContainer.WAVE, result.container)
            assertEquals(AudioTags(artist = "Audipp Test"), result.waveInfo)
        }
        val unpadded = ascii("INAM") + le32(1) + ascii("a")
        val result = read(waveWithList(riffChunk("LIST", prefix + unpadded)))
        assertEquals(AudioTags(title = "a", artist = "Audipp Test"), result.waveInfo)
    }

    @Test
    fun waveKeepsReadableInfoWhenItReachesTheSharedInspectionBudget() {
        val prefix = ascii("INFO") + riffChunk("INAM", ascii("Audipp Test\u0000"))
        val headers = List(512) { riffChunk("JUNK", byteArrayOf()) }.reduce(ByteArray::plus)
        val wave = waveWithList(riffChunk("LIST", prefix + headers))
        var reads = 0
        val result = probeAudioContainer(wave.size.toLong(), "track.wav") { offset, count ->
            reads++
            wave.copyOfRange(offset.toInt(), offset.toInt() + count)
        } as AudioProbeResult.Identified
        assertEquals(512, reads)
        assertEquals(AudioTags(title = "Audipp Test"), result.waveInfo)
    }

    @Test
    fun nonPcmWaveRequiresStructuralValidationButHasNoPcmLayout() {
        val alaw = wave(encoding = 6, storage = 8, valid = 8)
        val result = read(alaw, "track.wav")
        assertEquals(AudioContainer.WAVE, result.container)
        assertNull(result.format.codec)
        assertNull(result.format.bitDepth)
        assertNull(result.pcm)
        assertNull(result.durationMs)
        assertRejected(alaw.copyOf(alaw.size - 1), AudioProbeProblem.MALFORMED)
    }

    @Test
    fun emptyTruncatedAndSpoofedFilesHaveSeparateReasons() {
        assertRejected(byteArrayOf(), AudioProbeProblem.EMPTY, "empty.wav")
        assertRejected(ascii("ordinary text"), AudioProbeProblem.EXTENSION_MISMATCH, "false.mp3")
        assertRejected(wave(1, 24, 20), AudioProbeProblem.EXTENSION_MISMATCH, "renamed.flac")
        assertRejected(ascii("ordinary text"), AudioProbeProblem.UNRECOGNIZED)
        assertRejected(wave(1, 24, 20).dropLast(1).toByteArray(), AudioProbeProblem.MALFORMED)
        assertRejected(ascii("fLaC"), AudioProbeProblem.MALFORMED)
        assertRejected(ascii("FRM8"), AudioProbeProblem.MALFORMED)
        assertRejected(ascii("DSD "), AudioProbeProblem.MALFORMED)
        assertEquals(AudioContainer.WAVE, read(wave(1, 24, 20), "no-hint.bin").container)
    }

    @Test
    fun recognizesMpegLayerThreeAdtsAndMp4WithoutFileNames() {
        val mp3 = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0x64) + ByteArray(413)
        val adts = byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50, 0x80.toByte(), 0x01, 0x1f, 0xfc.toByte(), 0)
        val mp4 = box("ftyp", ascii("M4A ") + be32(0)) + box("moov", byteArrayOf())
        assertEquals(AudioContainer.MP3, read(mp3).container)
        assertEquals(AudioContainer.ADTS, read(adts).container)
        assertEquals(AudioContainer.MP4, read(mp4).container)
        assertNull(read(mp3).format.bitDepth)
        assertNull(read(adts).format.bitDepth)
        assertRejected(mp3.copyOf(416), AudioProbeProblem.MALFORMED)
        assertRejected(adts.copyOf(7), AudioProbeProblem.MALFORMED)
        assertRejected(mp4.copyOf(15), AudioProbeProblem.MALFORMED)
        assertRejected(mp4.copyOf(16), AudioProbeProblem.MALFORMED)
    }

    @Test
    fun imageBrandsBypassMovieValidation() {
        for (brand in listOf("avif", "avis", "heic", "heix", "mif1")) {
            val image = box("ftyp", ascii(brand) + be32(0)) + box("meta", be32(0))
            assertRejected(image, AudioProbeProblem.NON_MEDIA, "cover.$brand")
            assertRejected(image, AudioProbeProblem.EXTENSION_MISMATCH, "track.m4a")
        }
        val audio = box("ftyp", ascii("M4A ") + be32(0))
        assertRejected(audio, AudioProbeProblem.MALFORMED, "track.m4a")
    }

    @Test
    fun flacReadsStreamInfoAndSkipsImagePayload() {
        val png = ascii("image/png")
        val pictureHeader = be32(3) + be32(png.size) + png + be32(0) +
            be32(3000) + be32(3000) + be32(24) + be32(0) + be32(2_000_000)
        val imageOffset = 42 + 4 + pictureHeader.size
        val fileSize = imageOffset + 2_000_000 + 9
        val metadata = ascii("fLaC") + byteArrayOf(0, 0, 0, 34) + streamInfo(192, 192) +
            be32(0x86000000.toInt() or (pictureHeader.size + 2_000_000)) + pictureHeader
        val probed = probeAudioContainer(fileSize.toLong(), null) { offset, count ->
            assertTrue(count <= 64)
            when {
                offset < metadata.size -> metadata.copyOfRange(offset.toInt(), offset.toInt() + count)
                offset == (fileSize - 9).toLong() -> byteArrayOf(0xff.toByte(), 0xf8.toByte(), 0x19, 0x18)
                else -> error("Unexpected access inside artwork")
            }
        } as AudioProbeResult.Identified
        assertEquals(96_000, probed.format.sampleRateHz)
        assertEquals(24, probed.format.bitDepth)
        assertEquals(2_000L, probed.durationMs)
        assertEquals(EmbeddedArtwork(imageOffset.toLong(), 2_000_000, "image/png"), probed.artwork)
    }

    @Test
    fun flacRejectsInvalidStreamInfoBlockSizes() {
        for ((min, max) in listOf(0 to 0, 15 to 192, 192 to 16)) {
            val bytes = ascii("fLaC") + byteArrayOf(0x80.toByte(), 0, 0, 34) + streamInfo(min, max) +
                byteArrayOf(0xff.toByte(), 0xf8.toByte(), 0x19, 0x18) + ByteArray(5)
            assertRejected(bytes, AudioProbeProblem.MALFORMED, "track.flac")
        }
    }

    @Test
    fun mp4LocatesCoverWithoutReadingItsPayload() {
        val data = box("data", be32(14) + be32(0) + ByteArray(32_768))
        val cover = box("ilst", box("covr", data))
        val movie = box("moov", box("udta", box("meta", be32(0) + cover)))
        val bytes = box("ftyp", ascii("M4A ") + be32(0)) + movie
        val imageStart = bytes.size - 32_768
        val result = probeAudioContainer(bytes.size.toLong(), "track.m4a") { offset, count ->
            assertTrue(offset + count <= imageStart)
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        } as AudioProbeResult.Identified
        assertEquals(EmbeddedArtwork(imageStart.toLong(), 32_768, "image/png"), result.artwork)
    }

    @Test
    fun flacReadsTheMusicBrainzReleaseFromVorbisCommentsAndIgnoresMalformedComments() {
        fun flac(comments: ByteArray): ByteArray = ascii("fLaC") + byteArrayOf(0, 0, 0, 34) + streamInfo(192, 192) +
            be32(0x84000000.toInt() or comments.size) + comments +
            byteArrayOf(0xff.toByte(), 0xf8.toByte(), 0x19, 0x18) + ByteArray(5)
        fun comment(value: String) = ascii(value).let { le32(it.size) + it }
        val vendor = comment("vendor")
        val tagged = vendor + le32(2) + comment("ALBUM=Two discs") +
            comment("musicbrainz_albumid=0E7A9C1B-2F4D-4C3B-9A8E-1D2C3B4A5F60")
        assertEquals("0e7a9c1b-2f4d-4c3b-9a8e-1d2c3b4a5f60", read(flac(tagged), "a.flac").releaseId)
        assertNull(read(flac(vendor + le32(1) + comment("MUSICBRAINZ_ALBUMID=not-an-mbid")), "a.flac").releaseId)
        // A comment count beyond the block leaves the release unknown instead of rejecting the audio.
        assertNull(read(flac(vendor + le32(5) + comment("ALBUM=x")), "a.flac").releaseId)
        // Two release values are ambiguous, so neither is used.
        assertNull(read(flac(vendor + le32(2) + comment("MUSICBRAINZ_ALBUMID=0e7a9c1b-2f4d-4c3b-9a8e-1d2c3b4a5f60") +
            comment("MUSICBRAINZ_ALBUMID=11111111-2f4d-4c3b-9a8e-1d2c3b4a5f60")), "a.flac").releaseId)
    }

    @Test
    fun mp4ReadsTheMusicBrainzReleaseFromTheItunesFreeformAtom() {
        fun freeform(name: String, value: String) = box("----",
            box("mean", be32(0) + ascii("com.apple.iTunes")) + box("name", be32(0) + ascii(name)) +
                box("data", be32(1) + be32(0) + ascii(value)))
        val items = box("ilst", box("\u00a9alb", box("data", be32(1) + be32(0) + ascii("Two discs"))) +
            freeform("MusicBrainz Album Type", "album") +
            freeform("MusicBrainz Album Id", "0e7a9c1b-2f4d-4c3b-9a8e-1d2c3b4a5f60"))
        val bytes = box("ftyp", ascii("M4A ") + be32(0)) + box("moov", box("udta", box("meta", be32(0) + items)))
        assertEquals("0e7a9c1b-2f4d-4c3b-9a8e-1d2c3b4a5f60", read(bytes, "a.m4a").releaseId)
    }

    @Test
    fun aBrokenOrOverBudgetMp4ItemListLeavesTheReleaseUnknownWithoutRejectingTheFile() {
        val cover = box("covr", box("data", be32(14) + be32(0) + ByteArray(16)))
        fun movie(items: ByteArray) = box("ftyp", ascii("M4A ") + be32(0)) +
            box("moov", box("udta", box("meta", be32(0) + box("ilst", cover + items))))
        val brokenMean = box("----", be32(4) + ascii("mean") + ByteArray(8))
        // Each unrelated freeform atom costs several reads, so 100 of them exceed the inspection budget.
        val manyItems = (1..100).fold(ByteArray(0)) { bytes, _ ->
            bytes + box("----", box("mean", be32(0) + ascii("com.apple.iTunes")) +
                box("name", be32(0) + ascii("MusicBrainz Album Type")) + box("data", be32(1) + be32(0) + ascii("album")))
        }
        for (items in listOf(brokenMean, manyItems)) {
            val result = read(movie(items), "a.m4a")
            assertNull(result.releaseId)
            assertEquals("image/png", result.artwork?.mimeType)
        }
    }

    @Test
    fun readsDsdSampleRateAndLengthWithoutDescribingDsdAsPcm() {
        val dsf = ascii("DSD ") + le64(28) + le64(92 + 8192) + le64(0) +
            ascii("fmt ") + le64(52) + le32(1) + le32(0) + le32(2) + le32(2) +
            le32(2_822_400) + le32(1) + le64(28_224) + le32(4096) + le32(0) +
            ascii("data") + le64(12 + 8192) + ByteArray(8192)
        val properties = ascii("SND ") +
            iff("FS  ", be32(2_822_400)) +
            iff("CHNL", byteArrayOf(0, 2) + ascii("SLFTSRGT")) +
            iff("CMPR", ascii("DSD ") + byteArrayOf(0))
        val form = ascii("DSD ") + iff("FVER", be32(0x01050000))
        val dff = iff("FRM8", form + iff("PROP", properties) + iff("DSD ", ByteArray(7056)))
        assertEquals(AudioContainer.DSF, read(dsf).container)
        assertEquals(AudioContainer.DFF, read(dff).container)
        for (bytes in listOf(dsf, dff)) {
            val result = read(bytes)
            assertEquals("audio/x-dsd", result.format.codec)
            assertEquals(2_822_400, result.format.sampleRateHz)
            assertEquals(2, result.format.channelCount)
            assertEquals(10L, result.durationMs)
            assertNull(result.format.bitDepth)
            assertNull(result.pcm)
            assertRejected(bytes.copyOf(bytes.size - 1), AudioProbeProblem.MALFORMED)
        }
    }

    @Test
    fun dffDistinguishesDstFromRawDsd() {
        val frames = iff("DSTF", byteArrayOf(1)) + iff("DSTC", be32(0)) +
            iff("DSTF", byteArrayOf(2)) + iff("DSTC", be32(0))
        val result = read(dst(2, frames), "track.dff")
        assertEquals("audio/x-dst", result.format.codec)
        assertEquals(26L, result.durationMs)
        assertNull(result.format.bitDepth)
    }

    @Test
    fun dstRejectsFrameCountMismatchAndOutOfBoundsFrames() {
        val frame = iff("DSTF", byteArrayOf(1))
        assertRejected(dst(2, frame), AudioProbeProblem.MALFORMED)
        assertRejected(dst(1, frame + frame), AudioProbeProblem.MALFORMED)
        assertRejected(dst(1, ascii("DSTF") + be64(4) + byteArrayOf(1, 0)), AudioProbeProblem.MALFORMED)
    }

    @Test
    fun dstLeavesDurationUnknownWhenFramesExceedTheInspectionBudget() {
        val frames = List(520) { iff("DSTF", byteArrayOf(1)) }.reduce(ByteArray::plus)
        val result = read(dst(520, frames, iff("ID3 ", ByteArray(10))))
        assertEquals("audio/x-dst", result.format.codec)
        assertNull(result.durationMs)
        assertEquals(10L, result.id3?.let { it.limit - it.offset })
    }

    private fun dst(declared: Int, frames: ByteArray, suffix: ByteArray = byteArrayOf()): ByteArray {
        val properties = ascii("SND ") +
            iff("FS  ", be32(2_822_400)) +
            iff("CHNL", byteArrayOf(0, 2) + ascii("SLFTSRGT")) +
            iff("CMPR", ascii("DST ") + byteArrayOf(0))
        val data = iff("FRTE", be32(declared) + byteArrayOf(0, 75)) + frames
        return iff("FRM8", ascii("DSD ") + iff("FVER", be32(0x01050000)) +
            iff("PROP", properties) + iff("DST ", data) + suffix)
    }

    @Test
    fun inspectionBudgetAndCancellationAreExplicit() {
        val chunks = List(514) { ascii("JUNK") + le32(0) }.fold(byteArrayOf(), ByteArray::plus)
        val wave = ascii("RIFF") + le32(4 + chunks.size) + ascii("WAVE") + chunks
        assertRejected(wave, AudioProbeProblem.INSPECTION_LIMIT)

        val cancelled = CancellationException()
        assertEquals(cancelled, assertThrows(CancellationException::class.java) {
            probeAudioContainer(12, null) { _, _ -> throw cancelled }
        })
    }

    private fun assertRejected(bytes: ByteArray, reason: AudioProbeProblem, name: String? = null) {
        assertEquals(AudioProbeResult.Rejected(reason), probe(bytes, name))
    }

    private fun read(bytes: ByteArray, name: String? = null): AudioProbeResult.Identified =
        probe(bytes, name) as AudioProbeResult.Identified

    private fun probe(bytes: ByteArray, name: String?): AudioProbeResult =
        probeAudioContainer(bytes.size.toLong(), name) { offset, count ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }

    private fun riffChunk(id: String, payload: ByteArray) =
        ascii(id) + le32(payload.size) + payload + ByteArray(payload.size % 2)

    private fun waveWithList(list: ByteArray, afterData: Boolean = false): ByteArray {
        val wave = wave(1, 24, 24)
        val chunks = if (afterData) wave.copyOfRange(8, wave.size) + list else
            wave.copyOfRange(8, 60) + list + wave.copyOfRange(60, wave.size)
        return ascii("RIFF") + le32(chunks.size) + chunks
    }

    private fun wave(encoding: Int, storage: Int, valid: Int): ByteArray {
        val alignment = storage / 8 * 2
        val format = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        format.putShort(0xfffe.toShort()).putShort(2).putInt(48_000).putInt(48_000 * alignment)
            .putShort(alignment.toShort()).putShort(storage.toShort()).putShort(22)
            .putShort(valid.toShort()).putInt(3).putShort(encoding.toShort())
            .put(byteArrayOf(0, 0, 0, 0, 16, 0, 128.toByte(), 0, 0, 170.toByte(), 0, 56, 155.toByte(), 113))
        val dataSize = alignment * 48
        return ascii("RIFF") + le32(4 + 8 + format.capacity() + 8 + dataSize) +
            ascii("WAVEfmt ") + le32(format.capacity()) + format.array() +
            ascii("data") + le32(dataSize) + ByteArray(dataSize)
    }

    private fun box(id: String, bytes: ByteArray) = be32(bytes.size + 8) + ascii(id) + bytes

    private fun streamInfo(min: Int, max: Int): ByteArray {
        val packed = (96_000L shl 44) or (1L shl 41) or (23L shl 36) or 192_000L
        return be32((min shl 16) or max) + ByteArray(6) + be64(packed) + ByteArray(16)
    }

    private fun iff(id: String, bytes: ByteArray) =
        ascii(id) + be64(bytes.size.toLong()) + bytes + ByteArray(bytes.size % 2)

    private fun ascii(value: String) = value.toByteArray(Charsets.US_ASCII)
    private fun be32(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun be64(value: Long) = ByteBuffer.allocate(8).putLong(value).array()
    private fun le32(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
    private fun le64(value: Long) = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
}

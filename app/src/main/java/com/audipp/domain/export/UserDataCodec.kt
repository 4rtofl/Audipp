package com.audipp.domain.export

import com.audipp.data.db.qualifiesPlay
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.VisualizerPreferences
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.ZoneId
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream

enum class ImportRejection { TOO_LARGE, CORRUPT, NOT_USER_DATA, UNSUPPORTED_VERSION, INVALID_CONTENT }

sealed interface UserDataDecoding {
    data class Accepted(val document: UserDataDocument) : UserDataDecoding
    data class Rejected(val reason: ImportRejection) : UserDataDecoding
}

/** 読み込みの入口。型・サイズ・版・内容をここで一度だけ検査し、通ったものだけを後段へ渡す。 */
object UserDataCodec {
    /** 書き出しと読み込みで同じ上限。読み込みは本文・文字列・型付きの値を同時に持つため、大きすぎない値にする。 */
    const val MAX_BYTES = 16 * 1024 * 1024

    private val json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        coerceInputValues = false
    }

    /** 全体を文字列にせず、出力へ直接書く。 */
    @OptIn(ExperimentalSerializationApi::class)
    fun encodeTo(document: UserDataDocument, output: OutputStream) = json.encodeToStream(document, output)

    /** 上限を超える入力は、それ以上読まずに拒否する。 */
    fun decode(input: InputStream): UserDataDecoding {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES + 1 - bytes.size()))
            if (read < 0) break
            bytes.write(buffer, 0, read)
            if (bytes.size() > MAX_BYTES) return rejected(ImportRejection.TOO_LARGE)
        }
        return decode(bytes.toByteArray())
    }

    fun decode(bytes: ByteArray): UserDataDecoding {
        if (bytes.size > MAX_BYTES) return UserDataDecoding.Rejected(ImportRejection.TOO_LARGE)
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return rejected(ImportRejection.CORRUPT)
        }
        // 木を作らずに、先頭の形式と版だけを読む。未知の項目は読み飛ばす。
        val header = try {
            headerJson.decodeFromString<Header>(text)
        } catch (_: IllegalArgumentException) {
            return rejected(ImportRejection.CORRUPT)
        }
        if (header.format != UserDataDocument.FORMAT) return rejected(ImportRejection.NOT_USER_DATA)
        // 新しい版は形が違うため、版が合わなければ内容の検査へ進めない。
        val version = header.schemaVersion ?: return rejected(ImportRejection.CORRUPT)
        if (version != UserDataDocument.SCHEMA_VERSION) return rejected(ImportRejection.UNSUPPORTED_VERSION)
        return try {
            val document = json.decodeFromString<UserDataDocument>(text)
            validate(document)
            UserDataDecoding.Accepted(document)
        } catch (_: IllegalArgumentException) {
            rejected(ImportRejection.INVALID_CONTENT)
        }
    }

    @Serializable
    private class Header(val format: String? = null, val schemaVersion: Int? = null)

    private val headerJson = Json { ignoreUnknownKeys = true }

    private fun rejected(reason: ImportRejection) = UserDataDecoding.Rejected(reason)

    // 失敗は IllegalArgumentException。呼び出し側が INVALID_CONTENT に変える。
    private fun validate(document: UserDataDocument) {
        require(document.exportedAtUtcMs >= 0)
        VisualizerPreferences(document.settings.visualizerEnabled, document.settings.visualizerFramesPerSecond)

        val playlists = document.playlists
        require(playlists.map { it.id }.toSet().size == playlists.size)
        require(playlists.map { it.name }.toSet().size == playlists.size)
        val entryIds = playlists.flatMap { playlist -> playlist.entries.map { it.entryId } }
        require(entryIds.toSet().size == entryIds.size)
        for (playlist in playlists) {
            require(playlist.id.isNotBlank() && playlist.name.isNotBlank() && playlist.name == playlist.name.trim())
            require(playlist.createdAtUtcMs >= 0 && playlist.updatedAtUtcMs >= 0 && playlist.revision >= 0)
            require(playlist.entries.all { it.entryId.isNotBlank() && it.variantId.isNotBlank() })
        }

        val history = document.history
        require(history.deletionGeneration >= 0)
        require(history.events.map { it.id }.toSet().size == history.events.size)
        val segmentIds = history.events.flatMap { event -> event.segments.map { it.id } }
        require(segmentIds.toSet().size == segmentIds.size)
        require(history.events.all { it.isImportable() })

        val profiles = document.deviceProfiles
        val components = profiles.components.map { it.toDomain() }
        require(components.map { it.id }.toSet().size == components.size)
        val profileModels = profiles.profiles.map { it.toDomain() }
        require(profileModels.map { it.id }.toSet().size == profileModels.size)
        val known = components.map { it.id }.toSet()
        require(profileModels.all { profile -> profile.components.all { it.componentId in known } })
    }
}

/** 書き出しと読み込みで同じ規則。満たさない試行は、書き出しから外す。 */
fun ExportedPlayEvent.isImportable(): Boolean =
    listOf(id, sessionId, entryId, trackId, variantId, sourceId).all(String::isNotBlank) &&
        sourceKind != SourceKind.PROVIDER &&
        isZone(timeZone) &&
        startUtcMs >= 0 && (sourceDurationMs == null || sourceDurationMs >= 0) && endUtcMs >= startUtcMs &&
        segments.sumOf { it.listenedMs } == playedMs &&
        qualified == qualifiesPlay(playedMs, sourceDurationMs) &&
        segments.all {
            it.id.isNotBlank() && isZone(it.timeZone) &&
                it.startUtcMs >= 0 && it.listenedMs >= 0 && it.sourceStartMs >= 0 &&
                it.sourceEndMs >= it.sourceStartMs && it.speed.isFinite() && it.speed > 0
        }

private fun isZone(id: String) = runCatching { ZoneId.of(id) }.isSuccess

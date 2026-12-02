package com.audipp.domain.export

import com.audipp.data.db.qualifiesPlay
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.VisualizerPreferences
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.contentOrNull

enum class ImportRejection { TOO_LARGE, CORRUPT, NOT_USER_DATA, UNSUPPORTED_VERSION, INVALID_CONTENT }

sealed interface UserDataDecoding {
    data class Accepted(val document: UserDataDocument) : UserDataDecoding
    data class Rejected(val reason: ImportRejection) : UserDataDecoding
}

/** 読み込みの入口。型・サイズ・版・内容をここで一度だけ検査し、通ったものだけを後段へ渡す。 */
object UserDataCodec {
    const val MAX_BYTES = 32 * 1024 * 1024

    private val json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        coerceInputValues = false
    }

    fun encode(document: UserDataDocument): String = json.encodeToString(document)

    /** 上限を超える入力は全体を読まずに拒否する。 */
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
        val root = try {
            json.parseToJsonElement(text)
        } catch (_: IllegalArgumentException) {
            return rejected(ImportRejection.CORRUPT)
        }
        if (root !is JsonObject) return rejected(ImportRejection.NOT_USER_DATA)
        if ((root["format"] as? JsonPrimitive)?.contentOrNull != UserDataDocument.FORMAT) {
            return rejected(ImportRejection.NOT_USER_DATA)
        }
        // 版だけを先に見る。新しい版は形が違うため、内容の検査へ進めない。
        val version = (root["schemaVersion"] as? JsonPrimitive)?.intOrNull ?: return rejected(ImportRejection.CORRUPT)
        if (version != UserDataDocument.SCHEMA_VERSION) return rejected(ImportRejection.UNSUPPORTED_VERSION)
        return try {
            val document = json.decodeFromJsonElement<UserDataDocument>(root)
            validate(document)
            UserDataDecoding.Accepted(document)
        } catch (_: IllegalArgumentException) {
            rejected(ImportRejection.INVALID_CONTENT)
        }
    }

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
        for (event in history.events) validate(event)

        val profiles = document.deviceProfiles
        val components = profiles.components.map { it.toDomain() }
        require(components.map { it.id }.toSet().size == components.size)
        val profileModels = profiles.profiles.map { it.toDomain() }
        require(profileModels.map { it.id }.toSet().size == profileModels.size)
        val known = components.map { it.id }.toSet()
        require(profileModels.all { profile -> profile.components.all { it.componentId in known } })
    }

    private fun validate(event: ExportedPlayEvent) {
        require(listOf(event.id, event.sessionId, event.entryId, event.trackId, event.variantId, event.sourceId).all(String::isNotBlank))
        require(event.sourceKind != SourceKind.PROVIDER)
        require(runCatching { ZoneId.of(event.timeZone) }.isSuccess)
        require(event.startUtcMs >= 0)
        require(event.sourceDurationMs == null || event.sourceDurationMs >= 0)
        require(event.endUtcMs == null || event.endUtcMs >= event.startUtcMs)
        require(event.segments.sumOf { it.listenedMs } == event.playedMs)
        require(event.qualified == qualifiesPlay(event.playedMs, event.sourceDurationMs))
        for (segment in event.segments) {
            require(segment.id.isNotBlank() && runCatching { ZoneId.of(segment.timeZone) }.isSuccess)
            require(segment.startUtcMs >= 0 && segment.listenedMs >= 0 && segment.sourceStartMs >= 0)
            require(segment.sourceEndMs >= segment.sourceStartMs)
            require(segment.speed.isFinite() && segment.speed > 0)
        }
    }
}

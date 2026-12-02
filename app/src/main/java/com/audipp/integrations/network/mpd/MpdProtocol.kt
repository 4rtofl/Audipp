package com.audipp.integrations.network.mpd

import com.audipp.integrations.network.NetworkFailure
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal const val MPD_DEFAULT_PORT = 6600
private const val MAX_LINE_BYTES = 8192
private const val MAX_REPLY_LINES = 100_000
private const val MAX_REPLY_CHARS = 4 * 1024 * 1024
private val ack = Regex("ACK \\[(\\d+)@\\d+] \\{[^}]*} .*")

/** Carries only the reason. Server text, URIs and passwords stay out of messages. */
internal class MpdFailure(val reason: NetworkFailure) : RuntimeException(reason.name)

internal class MpdReply(val pairs: List<Pair<String, String>>, val ack: Int? = null) {
    fun value(key: String): String? = pairs.firstOrNull { it.first == key }?.second
    fun values(key: String): List<String> = pairs.filter { it.first == key }.map { it.second }
}

/** Arguments are always quoted. Control characters cannot be encoded in a line protocol, so they are rejected. */
internal fun mpdCommand(name: String, vararg arguments: String): ByteArray {
    val line = StringBuilder(name)
    for (argument in arguments) {
        if (argument.any { it.isISOControl() } || argument.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) != argument) {
            throw MpdFailure(NetworkFailure.INVALID_INPUT)
        }
        line.append(" \"").append(argument.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
    }
    val bytes = line.append('\n').toString().toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_LINE_BYTES) throw MpdFailure(NetworkFailure.INVALID_INPUT)
    return bytes
}

internal fun mpdList(vararg commands: ByteArray): ByteArray =
    commands.fold("command_list_begin\n".toByteArray()) { all, next -> all + next } + "command_list_end\n".toByteArray()

internal fun ackFailure(code: Int): NetworkFailure = when (code) {
    3, 4 -> NetworkFailure.AUTH_REQUIRED
    5 -> NetworkFailure.UNSUPPORTED
    50 -> NetworkFailure.MISSING
    else -> NetworkFailure.INVALID_INPUT
}

internal fun readMpdLine(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    while (true) {
        val next = input.read()
        if (next < 0) throw EOFException()
        if (next == '\n'.code) break
        if (bytes.size() >= MAX_LINE_BYTES) throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
        bytes.write(next)
    }
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: CharacterCodingException) {
        throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
    }
}

internal fun readMpdReply(input: InputStream): MpdReply {
    val pairs = ArrayList<Pair<String, String>>()
    var chars = 0
    while (true) {
        val line = readMpdLine(input)
        if (line == "OK") return MpdReply(pairs)
        if (line.startsWith("ACK ")) {
            val code = ack.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull() ?: throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
            return MpdReply(emptyList(), code)
        }
        chars += line.length
        val separator = line.indexOf(": ")
        if (separator <= 0 || pairs.size >= MAX_REPLY_LINES || chars > MAX_REPLY_CHARS) throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
        pairs += line.substring(0, separator) to line.substring(separator + 2)
    }
}

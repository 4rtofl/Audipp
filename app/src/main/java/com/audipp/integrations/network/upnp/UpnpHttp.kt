package com.audipp.integrations.network.upnp

import com.audipp.integrations.network.NetworkFailure
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

internal class UpnpResponse(val status: Int, val body: ByteArray)
internal class UpnpPost(val soapAction: String, val body: ByteArray)

private const val HTTP_HEADERS_LIMIT = 16 * 1024
private const val HTTP_CHUNK_FRAMING_LIMIT = 128 * 1024
private val httpStatus = Regex("HTTP/1\\.[01] ([1-5][0-9]{2})(?: [ -~]*)?")
internal val headerName = Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")
private val chunkSize = Regex("[0-9a-fA-F]{1,8}")

internal class UpnpMediaHeaders(
    val length: Long?,
    val contentType: String?,
    val entityTag: String?,
    val lastModified: String?,
)

internal fun upnpHttp(socket: Socket, peer: UpnpPeer, uri: URI, post: UpnpPost?): UpnpResponse {
    val input = requestUpnpHttp(socket, peer, uri, post)
    val response = readHeaders(input, media = false)
    val body = ByteArrayOutputStream()
    readBody(input, response, limit = MAX_UPNP_XML_BYTES.toLong()) { buffer, count ->
        body.write(buffer, 0, count)
        true
    }
    return UpnpResponse(response.status, body.toByteArray())
}

internal fun upnpMediaHttp(
    socket: Socket,
    peer: UpnpPeer,
    uri: URI,
    headers: (UpnpMediaHeaders) -> Unit,
    consume: (ByteArray, Int) -> Boolean,
): Long {
    val input = requestUpnpHttp(socket, peer, uri, null)
    val response = readHeaders(input, media = true)
    headers(UpnpMediaHeaders(
        response.length, response.contentType, response.entityTag, response.lastModified,
    ))
    return readBody(input, response, limit = null, consume = consume)
}

// 選択した LAN と固定アドレスへの束縛は呼出側で行う。
private fun requestUpnpHttp(socket: Socket, peer: UpnpPeer, uri: URI, post: UpnpPost?): InputStream {
    socket.soTimeout = 3_000
    socket.connect(InetSocketAddress(peer.address, uri.httpPort), 3_000)
    val asciiUri = URI(uri.toASCIIString())
    val path = asciiUri.rawPath.ifEmpty { "/" } + asciiUri.rawQuery?.let { "?$it" }.orEmpty()
    val host = uri.host + if (uri.port == -1) "" else ":${uri.port}"
    val output = socket.getOutputStream()
    val headers = buildString {
        append(if (post == null) "GET " else "POST ")
        append("$path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\nAccept-Encoding: identity\r\n")
        if (post != null) {
            append("Content-Type: text/xml; charset=\"utf-8\"\r\n")
            append("SOAPAction: \"${post.soapAction}\"\r\nContent-Length: ${post.body.size}\r\n")
        }
        append("\r\n")
    }
    output.write(headers.toByteArray(Charsets.US_ASCII))
    post?.let { output.write(it.body) }
    output.flush()
    return BufferedInputStream(socket.getInputStream())
}

private class HttpResponseHeaders(
    val status: Int,
    val length: Long?,
    val chunked: Boolean,
    val contentType: String?,
    val entityTag: String?,
    val lastModified: String?,
)

private fun readHeaders(input: InputStream, media: Boolean): HttpResponseHeaders {
    val headersBudget = LineBudget(HTTP_HEADERS_LIMIT)
    val status = httpStatus.matchEntire(headersBudget.read(input))?.groupValues?.get(1)?.toInt()
        ?: invalidUpnpResponse()
    when (status) {
        200 -> Unit
        500 -> if (media) throw UpnpException(NetworkFailure.IO)
        401, 403 -> throw UpnpException(NetworkFailure.AUTH_REQUIRED)
        404, 410 -> if (media) throw UpnpException(NetworkFailure.MISSING) else invalidUpnpResponse()
        else -> invalidUpnpResponse()
    }
    val fields = mutableMapOf<String, String>()
    while (true) {
        val line = headersBudget.read(input)
        if (line.isEmpty()) break
        val (name, value) = header(line)
        val relevant = when (name) {
            "content-length", "transfer-encoding", "content-encoding" -> true
            "content-type", "etag", "last-modified", "content-range" -> media
            else -> false
        }
        if (relevant && fields.put(name, value) != null) invalidUpnpResponse()
    }
    val length = fields["content-length"]?.let { value ->
        value.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }?.toLongOrNull()
            ?: invalidUpnpResponse()
    }
    val transferEncoding = fields["transfer-encoding"]
    val chunked = transferEncoding.equals("chunked", ignoreCase = true)
    if ((transferEncoding != null && (!chunked || length != null)) ||
        fields["content-encoding"]?.equals("identity", ignoreCase = true) == false ||
        "content-range" in fields
    ) invalidUpnpResponse()
    return HttpResponseHeaders(status, length, chunked, fields["content-type"], fields["etag"], fields["last-modified"])
}

private fun readBody(
    input: InputStream,
    response: HttpResponseHeaders,
    limit: Long?,
    consume: (ByteArray, Int) -> Boolean,
): Long {
    val buffer = ByteArray(8192)
    var total = 0L
    fun copy(length: Long?): Boolean {
        if (limit != null && length != null && length > limit - total) invalidUpnpResponse()
        var remaining = length
        while (remaining != 0L) {
            val count = input.read(buffer, 0, minOf(remaining ?: buffer.size.toLong(), buffer.size.toLong()).toInt())
            if (count < 0) {
                if (remaining == null) break
                if (limit != null) invalidUpnpResponse()
                throw EOFException()
            }
            if (limit != null && count > limit - total) invalidUpnpResponse()
            total += count
            if (!consume(buffer, count)) return false
            remaining = remaining?.minus(count)
        }
        return true
    }

    if (response.chunked) {
        val framing = LineBudget(HTTP_CHUNK_FRAMING_LIMIT)
        while (true) {
            val lines = if (limit == null) LineBudget(HTTP_HEADERS_LIMIT) else framing
            val size = lines.read(input).substringBefore(';').trim()
                .takeIf(chunkSize::matches)?.toLongOrNull(16) ?: invalidUpnpResponse()
            if (size == 0L) break
            if (!copy(size)) return total
            if (lines.read(input).isNotEmpty()) invalidUpnpResponse()
        }
        while (true) {
            val trailer = framing.read(input)
            if (trailer.isEmpty()) break
            header(trailer)
        }
    } else {
        copy(response.length)
    }
    return total
}

private fun header(line: String): Pair<String, String> {
    val name = line.substringBefore(':')
    if (':' !in line || !headerName.matches(name)) invalidUpnpResponse()
    return name.lowercase() to line.substringAfter(':').trim()
}

private class LineBudget(private var remaining: Int) {
    fun read(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            when (val value = next(input)) {
                13 -> {
                    if (next(input) != 10) invalidUpnpResponse()
                    return line.toString()
                }
                9, in 32..126 -> line.append(value.toChar())
                else -> invalidUpnpResponse()
            }
        }
    }

    private fun next(input: InputStream): Int {
        if (remaining-- <= 0) invalidUpnpResponse()
        return input.read()
    }
}

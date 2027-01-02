package com.audipp.integrations.network.upnp

import com.audipp.domain.model.AudioFormat
import com.audipp.integrations.network.validNetworkText
import java.net.URI

private const val DIDL = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
private const val DC = "http://purl.org/dc/elements/1.1/"
private const val UPNP = "urn:schemas-upnp-org:metadata-1-0/upnp/"
private val audioMime = Regex("audio/[a-z0-9!#$&^_.+-]+")
private val audioPlaylistTypes = setOf("audio/mpegurl", "audio/x-mpegurl", "audio/x-scpls")
private val duration = Regex("([+-]?)([0-9]{0,12}):([0-5][0-9]):([0-5][0-9])(?:\\.([0-9]*)(?:/([0-9]{1,9}))?)?")

internal fun upnpAudioMime(value: String): String? =
    value.substringBefore(';').trim().lowercase().takeIf { audioMime.matches(it) && it !in audioPlaylistTypes }

internal class UpnpDidlEntry(
    val id: String,
    val parentId: String,
    val title: String,
    val isDirectory: Boolean,
    val isAudio: Boolean,
    val resource: UpnpAudioResource?,
)

internal class UpnpAudioResource(
    val uri: URI,
    val protocolInfo: String,
    val format: AudioFormat,
    val durationMs: Long?,
    val size: Long?,
)

internal fun parseDidl(root: UpnpXml, origin: URI): List<UpnpDidlEntry> {
    if (root.name != "DIDL-Lite" || root.namespace != DIDL) invalidUpnpResponse()
    return root.children.map { node ->
        if (node.namespace != DIDL || node.name !in setOf("container", "item")) invalidUpnpResponse()
        val id = node.attribute("id")?.takeIf(::validNetworkText) ?: invalidUpnpResponse()
        val parent = node.attribute("parentID")?.takeIf(::validNetworkText) ?: invalidUpnpResponse()
        val title = node.element("title", DC)?.leaf()?.takeIf(::validNetworkText) ?: invalidUpnpResponse()
        val type = node.element("class", UPNP)?.leaf()?.takeIf(::validNetworkText) ?: invalidUpnpResponse()
        val directory = node.name == "container"
        val resource = if (directory) null else node.elements("res").firstNotNullOfOrNull { audioResource(it, origin) }
        UpnpDidlEntry(
            id, parent, title, directory,
            !directory && (resource != null || type == "object.item.audioItem" || type.startsWith("object.item.audioItem.")),
            resource,
        )
    }
}

private fun audioResource(node: UpnpXml, origin: URI): UpnpAudioResource? {
    val value = node.leaf()
    val info = node.attribute("protocolInfo") ?: invalidUpnpResponse()
    val parts = info.split(':', limit = 4)
    if (parts.size != 4 || parts.any(String::isEmpty)) invalidUpnpResponse()
    val mime = upnpAudioMime(parts[2]) ?: return null
    if (parts[0] != "http-get" || !node.attribute("protection").isNullOrBlank()) return null
    val uri = httpUri(value)?.takeIf {
        origin.host.equals(it.host, ignoreCase = true) && origin.httpPort == it.httpPort
    } ?: return null
    val millis = node.attribute("duration")?.let {
        val match = duration.matchEntire(it) ?: invalidUpnpResponse()
        val (sign, h, m, s, fraction, denominator) = match.destructured
        val fractionMs = if (denominator.isEmpty()) fraction.take(3).padEnd(3, '0').toLong() else {
            val divisor = denominator.toLong()
            val numerator = fraction.toLongOrNull()?.takeIf { n -> n in 0 until divisor } ?: invalidUpnpResponse()
            numerator * 1000 / divisor
        }
        if (sign == "-") null else {
            ((h.ifEmpty { "0" }.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + fractionMs
        }
    }
    fun positive(name: String): Int? = node.attribute(name)?.let {
        it.toIntOrNull()?.takeIf { value -> value > 0 } ?: invalidUpnpResponse()
    }
    val size = node.attribute("size")?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: invalidUpnpResponse() }
    if (size == 0L) return null
    return UpnpAudioResource(
        uri, info, AudioFormat(mime, positive("sampleFrequency"), positive("bitsPerSample"), positive("nrAudioChannels")),
        millis, size,
    )
}

private fun UpnpXml.leaf(): String {
    if (children.isNotEmpty()) invalidUpnpResponse()
    return text.toString().trim()
}

package com.audipp.integrations.network.upnp

import com.audipp.domain.model.AudioFormat
import com.audipp.domain.model.Availability
import com.audipp.domain.model.PlaybackCapabilities
import com.audipp.domain.model.SourceId
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.SourceRef
import com.audipp.domain.model.TrackId
import com.audipp.domain.model.TrackVariant
import com.audipp.domain.model.VariantId
import com.audipp.integrations.network.DirectoryRequest
import com.audipp.integrations.network.NetworkCalls
import com.audipp.integrations.network.NetworkDirectory
import com.audipp.integrations.network.NetworkEndpoint
import com.audipp.integrations.network.NetworkFailure
import com.audipp.integrations.network.NetworkLibraryAdapter
import com.audipp.integrations.network.NetworkLibraryClient
import com.audipp.integrations.network.NetworkMedia
import com.audipp.integrations.network.NetworkProtocol
import com.audipp.integrations.network.NetworkResult
import com.audipp.playback.source.AdapterResolution
import com.audipp.playback.source.ResolutionRequest
import com.audipp.playback.source.SourceDescriptor
import com.audipp.playback.source.TargetKind
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val PAGE_SIZE = 100
private const val MAX_DIRECTORY_SCAN = 20_000
private val browseInputs = setOf("ObjectID", "BrowseFlag", "Filter", "StartingIndex", "RequestedCount", "SortCriteria")
private val browseOutputs = setOf("Result", "NumberReturned", "TotalMatches", "UpdateID")

internal class UpnpLibrary(
    private val control: UpnpControlPoint,
    private val device: UpnpDevice,
    calls: NetworkCalls = NetworkCalls(),
) {
    private val origin = device.candidate.peer.location
    private val endpoint = NetworkEndpoint(NetworkProtocol.UPNP, origin.toString())
    private val scope = "${endpoint.uri}\u0000${device.candidate.udn}"

    val rootDirectoryId = id("dir", "0")
    private val directories = Entries<String>(4_096)
    private val media = Entries<UpnpDidlEntry>(4_096)
    private val selections = Entries<Selection>(128)

    private val adapter = object : NetworkLibraryAdapter {
        override val endpoint get() = this@UpnpLibrary.endpoint

        override suspend fun listDirectory(request: DirectoryRequest, credential: ByteArray?) =
            list(request, UpnpDidlEntry::isDirectory) { entry ->
                val id = id("dir", entry.id)
                directories.put(id, entry.id)
                NetworkDirectory(id, entry.title)
            }

        override suspend fun listMedia(request: DirectoryRequest, credential: ByteArray?) =
            list(request, UpnpDidlEntry::isAudio) { entry ->
                val id = id("media", entry.id)
                media.put(id, entry)
                NetworkMedia(variant(entry, id), entry.title)
            }

        override suspend fun resolveStream(request: ResolutionRequest, credential: ByteArray?) = resolve(request)
    }

    val client = NetworkLibraryClient(adapter, calls)

    // 読み出しを開始した後は、旧データと再試行の結果を混ぜない。
    suspend fun readSequential(
        descriptor: SourceDescriptor.DeviceResource,
        consume: (ByteArray, Int) -> Unit,
    ): NetworkResult<Long> {
        val selection = selections[descriptor.handle] ?: return failure(NetworkFailure.REFRESH_REQUIRED)
        val current = checkCurrentMedia(selection.objectId, selection.variant)
        if (current is NetworkResult.Failure) return current.also { release(descriptor) }
        val resource = selection.resource
        val expected = selection.headers
        var availableLength = resource.size ?: expected.length
        var delivered = 0L
        val result = control.readMedia(device, resource.uri, headers = { headers ->
            if ((expected.entityTag != null && expected.entityTag != headers.entityTag) ||
                (expected.lastModified != null && expected.lastModified != headers.lastModified) ||
                (expected.contentType != null && expected.contentType != headers.contentType)
            ) throw UpnpException(NetworkFailure.STALE_RESPONSE)
            checkMediaHeaders(headers, availableLength)
            availableLength = availableLength ?: headers.length
        }) { bytes, count ->
            if (selections[descriptor.handle] !== selection) throw UpnpException(NetworkFailure.REFRESH_REQUIRED)
            if (availableLength?.let { count > it - delivered } == true) {
                throw UpnpException(NetworkFailure.STALE_RESPONSE)
            }
            consume(bytes, count)
            delivered += count
            true
        }
        return when {
            result is NetworkResult.Failure -> result.also { release(descriptor) }
            selections[descriptor.handle] !== selection -> failure(NetworkFailure.REFRESH_REQUIRED)
            delivered == 0L || availableLength?.let { it != delivered } == true ->
                failure(NetworkFailure.IO).also { release(descriptor) }
            else -> result
        }
    }

    fun release(descriptor: SourceDescriptor.DeviceResource) {
        selections.remove(descriptor.handle)
    }

    private suspend fun <T> list(
        request: DirectoryRequest,
        filter: (UpnpDidlEntry) -> Boolean,
        convert: (UpnpDidlEntry) -> T,
    ): NetworkResult<List<T>> {
        val directory = if (request.directoryId == rootDirectoryId) "0" else directories[request.directoryId]
            ?: return failure(NetworkFailure.REFRESH_REQUIRED)
        val entries = ArrayList<UpnpDidlEntry>(request.limit)
        val seen = HashSet<String>()
        var offset = 0
        var toSkip = request.offset
        var updateId: Long? = null
        var total: Long? = null
        while (entries.size < request.limit) {
            val count = minOf(PAGE_SIZE, MAX_DIRECTORY_SCAN - offset)
            if (count == 0) return failure(NetworkFailure.DIRECTORY_LIMIT_EXCEEDED)
            val page = when (val result = browse(directory, offset, count)) {
                is NetworkResult.Failure -> return result
                is NetworkResult.Success -> result.value
            }
            if (updateId != null && (updateId != page.updateId || total != page.total)) {
                return failure(NetworkFailure.STALE_RESPONSE)
            }
            updateId = page.updateId
            total = page.total
            if (page.entries.any { it.parentId != directory || it.id == directory || !seen.add(it.id) }) {
                return failure(NetworkFailure.INVALID_RESPONSE)
            }
            for (entry in page.entries) {
                if (!filter(entry)) continue
                if (toSkip > 0) toSkip--
                else entries.add(entry)
                if (entries.size == request.limit) break
            }
            offset += page.entries.size
            if (total != null && offset >= total) break
        }
        currentCoroutineContext().ensureActive()
        return NetworkResult.Success(entries.map(convert))
    }

    private suspend fun resolve(request: ResolutionRequest): NetworkResult<AdapterResolution.Available> {
        if (request.context.target.kind != TargetKind.DEVICE) return failure(NetworkFailure.UNSUPPORTED)
        val sourceId = request.variant.source.sourceId.value
        val entry = media[sourceId] ?: return failure(NetworkFailure.REFRESH_REQUIRED)
        val selected = variant(entry, sourceId)
        if (selected.trackId != request.variant.trackId) return failure(NetworkFailure.INVALID_INPUT)
        if (selected != request.variant) return failure(NetworkFailure.STALE_RESPONSE)
        val resource = entry.resource ?: return failure(NetworkFailure.UNSUPPORTED)
        val current = checkCurrentMedia(entry.id, selected)
        if (current is NetworkResult.Failure) return current
        var headers: UpnpMediaHeaders? = null
        when (val probe = control.readMedia(device, resource.uri, headers = {
            checkMediaHeaders(it, resource.size)
            headers = it
        }) { _, count ->
            if (resource.size?.let { count > it } == true) throw UpnpException(NetworkFailure.STALE_RESPONSE)
            false
        }) {
            is NetworkResult.Failure -> return probe
            is NetworkResult.Success -> if (probe.value == 0L) return failure(NetworkFailure.UNSUPPORTED)
        }
        val descriptor = SourceDescriptor.DeviceResource(UUID.randomUUID().toString())
        currentCoroutineContext().ensureActive()
        selections.put(descriptor.handle, Selection(entry.id, selected, resource, checkNotNull(headers)))
        return NetworkResult.Success(AdapterResolution.Available(
            selected.variantId, selected.source.sourceId, descriptor, PlaybackCapabilities(canPlay = true),
        ))
    }

    private suspend fun checkCurrentMedia(id: String, expected: TrackVariant): NetworkResult<Unit> =
        when (val result = browse(id, offset = 0, count = 1, metadata = true)) {
            is NetworkResult.Failure -> result
            is NetworkResult.Success -> {
                val entry = result.value.entries.single()
                if (entry.id == id && variant(entry, expected.source.sourceId.value) == expected) {
                    NetworkResult.Success(Unit)
                } else failure(NetworkFailure.STALE_RESPONSE)
            }
        }

    private suspend fun browse(id: String, offset: Int, count: Int, metadata: Boolean = false): NetworkResult<Page> {
        val action = device.services[CONTENT_DIRECTORY]?.actions?.get("Browse")
        if (!upnpTypeMatches(device.candidate.type, MEDIA_SERVER) ||
            action == null || action.input != browseInputs || action.output != browseOutputs
        ) return failure(NetworkFailure.UNSUPPORTED)
        val result = control.invoke(device, CONTENT_DIRECTORY, "Browse", mapOf(
            "ObjectID" to id,
            "BrowseFlag" to if (metadata) "BrowseMetadata" else "BrowseDirectChildren",
            "Filter" to "*",
            "StartingIndex" to offset.toString(),
            "RequestedCount" to count.toString(),
            "SortCriteria" to "",
        ))
        if (result is NetworkResult.Failure) return result
        val soap = (result as NetworkResult.Success).value
        return try {
            fun ui4(name: String): Long = soap[name]?.trim()?.toLongOrNull()?.takeIf { it in 0..0xffffffffL }
                ?: invalidUpnpResponse()
            val returned = ui4("NumberReturned")
            val reportedTotal = ui4("TotalMatches")
            val total = reportedTotal.takeUnless { it == 0L && returned > 0L }
            if (returned > count || (total != null && returned > (total - offset).coerceAtLeast(0)) ||
                (returned == 0L && total != null && offset < total) ||
                (metadata && (returned != 1L || total != 1L))
            ) invalidUpnpResponse()
            val context = currentCoroutineContext()
            val entries = parseDidl(soap.embeddedXml("Result") { context.ensureActive() }, origin)
            if (entries.size.toLong() != returned) invalidUpnpResponse()
            NetworkResult.Success(Page(entries, total, ui4("UpdateID")))
        } catch (error: UpnpException) {
            failure(error.failure)
        }
    }

    private fun variant(entry: UpnpDidlEntry, sourceId: String): TrackVariant {
        val resource = entry.resource
        val version = id("variant", listOf(
            entry.id, entry.parentId, entry.title, resource?.uri, resource?.protocolInfo,
            resource?.format, resource?.durationMs, resource?.size,
        ).joinToString("\u0000"))
        return TrackVariant(
            VariantId(version), TrackId(id("track", entry.id)),
            SourceRef(SourceId(sourceId), SourceKind.NETWORK,
                availability = if (resource == null) Availability.UNSUPPORTED else Availability.PLAYABLE),
            durationMs = resource?.durationMs,
            format = resource?.format ?: AudioFormat(),
        )
    }

    private fun id(kind: String, value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$scope\u0000$value".toByteArray(Charsets.UTF_8))
        return "upnp:$kind:" + digest.joinToString("") { "%02x".format(it) }
    }

    private class Page(val entries: List<UpnpDidlEntry>, val total: Long?, val updateId: Long)
    private class Selection(
        val objectId: String,
        val variant: TrackVariant,
        val resource: UpnpAudioResource,
        val headers: UpnpMediaHeaders,
    )

    private class Entries<T>(private val limit: Int) {
        private val values = LinkedHashMap<String, T>(16, 0.75f, true)

        @Synchronized
        operator fun get(id: String): T? = values[id]

        @Synchronized
        fun put(id: String, value: T) {
            values[id] = value
            if (values.size > limit) values.remove(values.keys.first())
        }

        @Synchronized
        fun remove(id: String) {
            values.remove(id)
        }
    }
}

private fun checkMediaHeaders(headers: UpnpMediaHeaders, expectedSize: Long?) {
    if (expectedSize != null && headers.length != null && headers.length != expectedSize) {
        throw UpnpException(NetworkFailure.STALE_RESPONSE)
    }
    val type = headers.contentType?.substringBefore(';')?.trim()?.lowercase()
    if (headers.length == 0L || (type != null && type != "application/octet-stream" && upnpAudioMime(type) == null)) {
        throw UpnpException(NetworkFailure.UNSUPPORTED)
    }
}

private fun failure(reason: NetworkFailure) = NetworkResult.Failure(reason)

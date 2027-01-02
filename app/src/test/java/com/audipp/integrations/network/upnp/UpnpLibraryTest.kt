package com.audipp.integrations.network.upnp

import com.audipp.domain.model.AudioFormat
import com.audipp.domain.model.Availability
import com.audipp.domain.model.ExecutionMode
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.TransitionId
import com.audipp.integrations.network.DirectoryRequest
import com.audipp.integrations.network.NetworkCallPolicy
import com.audipp.integrations.network.NetworkCalls
import com.audipp.integrations.network.NetworkFailure
import com.audipp.integrations.network.NetworkResult
import com.audipp.playback.source.AdapterKey
import com.audipp.playback.source.NetworkLibrarySourceAdapter
import com.audipp.playback.source.PlaybackTarget
import com.audipp.playback.source.ResolutionContext
import com.audipp.playback.source.ResolutionFailure
import com.audipp.playback.source.ResolutionRequest
import com.audipp.playback.source.SourceDescriptor
import com.audipp.playback.source.SourceResolution
import com.audipp.playback.source.SourceResolver
import com.audipp.playback.source.TargetKind
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpnpLibraryTest {
    private val network = FixtureNetwork()
    private val context = ResolutionContext(PlaybackTarget("phone", TargetKind.DEVICE), 1, TransitionId("play-1"))
    private val calls = NetworkCalls(NetworkCallPolicy(initialBackoffMs = 1, maxBackoffMs = 1))
    private val requested = mutableListOf<Pair<Int, Int>>()
    private val mediaUrl = TEST_URL.substringBefore("/upnp/") + "/music/song.flac"
    private var items = listOf(item("song"))
    private var metadata = { _: String -> page(items.single(), 1, 1) }
    private var children: suspend (String, Int, Int) -> UpnpResponse = { _, offset, limit ->
        val entries = items.drop(offset).take(limit)
        page(entries.joinToString(""), entries.size, items.size)
    }

    @Test fun `千件を超える混在一覧を実返却件数でめくり種類別の位置を維持する`() = runBlocking {
        val count = 1_205
        val albumId = "album<&"
        val roots = (0 until count).map { index ->
            if (index % 60 == 0) container(if (index == 0) albumId else "album-$index") else item("track-$index")
        }
        children = { id, offset, limit ->
            val records = if (id == "0") roots else {
                assertEquals(albumId, id)
                listOf(item("nested", parent = id))
            }
            val entries = records.drop(offset).take(minOf(limit, 87))
            page(entries.joinToString(""), entries.size, records.size)
        }
        val library = openLibrary()
        val first = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId, limit = 1_000)))
        assertEquals(1_000, first.size)
        assertEquals(listOf(0 to 100, 87 to 100, 174 to 100), requested.take(3))
        val rest = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId, offset = 1_000)))
        val last = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId, offset = 1_100)))
        assertEquals((1 until count).filter { it % 60 != 0 }.map { "track-$it" }, (first + rest + last).map { it.name })
        assertEquals(count - 21, (first + rest + last).map { it.variant.source.sourceId }.distinct().size)
        val albums = value(library.client.listDirectory(DirectoryRequest(library.rootDirectoryId)))
        assertEquals(21, albums.size)
        assertEquals("nested", value(library.client.listMedia(DirectoryRequest(albums.first().id))).single().name)
    }

    @Test fun `途中切断は空完了にせず再試行は先頭から同じ機器を読む`() = runBlocking {
        val library = openLibrary()
        val request = DirectoryRequest(library.rootDirectoryId, limit = 2)
        var dropConnection = true
        children = { _, offset, _ ->
            if (offset == 1 && dropConnection) throw UpnpException(NetworkFailure.OFFLINE)
            page(item("track-$offset"), 1, 2)
        }
        assertFailure(NetworkFailure.OFFLINE, library.client.listMedia(request))
        assertEquals(listOf(0, 1, 0, 1, 0, 1), requested.map { it.first })
        requested.clear()
        dropConnection = false
        assertEquals(listOf("track-0", "track-1"), value(library.client.listMedia(request)).map { it.name })
        assertEquals(listOf(0, 1), requested.map { it.first })
    }

    @Test fun `途中のタイムアウトと権限の取消を理由付きで返す`() = runBlocking {
        val library = openLibrary()
        val request = DirectoryRequest(library.rootDirectoryId)
        children = { _, offset, _ ->
            if (offset > 0) throw UpnpException(NetworkFailure.TIMEOUT)
            page(item("first"), 1, 2)
        }
        assertFailure(NetworkFailure.TIMEOUT, library.client.listMedia(request))
        assertEquals(listOf(0, 1, 0, 1, 0, 1), requested.map { it.first })
        requested.clear()
        children = { _, _, _ ->
            network.failure = NetworkFailure.PERMISSION_REQUIRED
            page(item("first"), 1, 2)
        }
        assertFailure(NetworkFailure.PERMISSION_REQUIRED, library.client.listMedia(request))
        assertEquals(listOf(0), requested.map { it.first })
        network.failure = null
        children = { _, _, _ -> page("", 0, 0) }
        assertEquals(emptyList<Any>(), value(library.client.listMedia(request)))
    }

    @Test fun `壊れたDIDLと不正な続きと更新版の違いを区別する`() = runBlocking {
        val library = openLibrary()
        val request = DirectoryRequest(library.rootDirectoryId)
        for ((reason, secondPage) in listOf(
            NetworkFailure.INVALID_RESPONSE to page("<item", 1, 2),
            NetworkFailure.INVALID_RESPONSE to page(item("other"), 0, 2),
            NetworkFailure.INVALID_RESPONSE to page("", 0, 2),
            NetworkFailure.INVALID_RESPONSE to page(item("first"), 1, 2),
            NetworkFailure.INVALID_RESPONSE to page(item("other", parent = "wrong"), 1, 2),
            NetworkFailure.INVALID_RESPONSE to browseResponse("<!DOCTYPE x [<!ENTITY external SYSTEM 'file:///local'>]><x>&external;</x>", 1, 2),
            NetworkFailure.STALE_RESPONSE to page(item("other"), 1, 2, update = 2),
        )) {
            children = { _, offset, _ -> if (offset == 0) page(item("first"), 1, 2) else secondPage }
            assertFailure(reason, library.client.listMedia(request))
        }
    }

    @Test fun `DIDLの形式を共通音源に渡し端末用計画から固定LAN上の音源を読める`() = runBlocking {
        val library = openLibrary()
        val entry = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single()
        assertEquals(AudioFormat("audio/flac", 96_000, 24, 2), entry.variant.format)
        assertEquals(3_723_456L, entry.variant.durationMs)
        assertEquals(Availability.PLAYABLE, entry.variant.source.availability)
        assertEquals(null, entry.variant.source.providerItemId)
        val local = resolver(library).resolve(ResolutionRequest(entry.variant, context)) as SourceResolution.Resolved.Playback
        assertEquals(ExecutionMode.LOCAL_DIRECT, local.plan.mode)
        assertEquals(entry.variant.source, local.plan.source)
        assertTrue(local.plan.capabilities.canPlay)
        assertFalse(local.plan.capabilities.canSeek)
        val descriptor = local.descriptor as SourceDescriptor.DeviceResource
        assertFalse(descriptor.handle.contains("192.168"))
        val output = ByteArrayOutputStream()
        assertEquals(4L, value(library.readSequential(descriptor) { bytes, count -> output.write(bytes, 0, count) }))
        assertArrayEquals("fLaC".toByteArray(), output.toByteArray())
        library.release(descriptor)
        assertFailure(NetworkFailure.REFRESH_REQUIRED, library.readSequential(descriptor) { _, _ -> error("released") })
        val target = context.copy(target = PlaybackTarget("renderer", TargetKind.RENDERER))
        assertFailure(NetworkFailure.UNSUPPORTED, library.client.resolveStream(ResolutionRequest(entry.variant, target)))
        assertEquals(listOf("MEDIA /music/song.flac", "MEDIA /music/song.flac"), network.events.filter { it.startsWith("MEDIA") })
    }

    @Test fun `SMBとSAFと別オリジンと資格を含むURIを通信にも計画にも渡さない`() = runBlocking {
        val library = openLibrary()
        for (uri in listOf(
            "smb://192.168.10.20/music/song.flac", "content://documents/tree/secret",
            "http://outside.example/song.flac", "http://192.168.10.20:8001/song.flac",
            "http://user:secret@192.168.10.20:8000/song.flac", "$mediaUrl?token=secret",
            "$mediaUrl#secret", "http://192.168.10.20:8000/%0a",
        )) {
            items = listOf(item("song", uri))
            val entry = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single()
            assertEquals(Availability.UNSUPPORTED, entry.variant.source.availability)
            val request = ResolutionRequest(entry.variant, context)
            assertFailure(NetworkFailure.UNSUPPORTED, library.client.resolveStream(request))
            assertEquals(SourceResolution.Unavailable(ResolutionFailure.PLAYBACK_UNSUPPORTED), resolver(library).resolve(request))
        }
        assertTrue(network.events.none { it.startsWith("MEDIA") || it.startsWith("DNS") })
    }

    @Test fun `再取得で媒体が変わった場合と消失した場合を区別する`() = runBlocking {
        val library = openLibrary()
        val request = ResolutionRequest(value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single().variant, context)
        metadata = { page(item("song", "$mediaUrl.new"), 1, 1) }
        assertFailure(NetworkFailure.STALE_RESPONSE, library.client.resolveStream(request))
        assertEquals(SourceResolution.Unavailable(ResolutionFailure.STALE_TRANSITION), resolver(library).resolve(request))
        metadata = { missing() }
        assertFailure(NetworkFailure.MISSING, library.client.resolveStream(request))
        assertTrue(network.events.none { it.startsWith("MEDIA") })
        items = listOf(item("song", "$mediaUrl.new"))
        val refreshed = value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single().variant
        assertEquals(request.variant.source.sourceId, refreshed.source.sourceId)
        assertFailure(NetworkFailure.STALE_RESPONSE, library.client.resolveStream(request))
    }

    @Test fun `資格要求とプローブ後の差し替えと配信中の切断を区別する`() = runBlocking {
        val library = openLibrary()
        val request = ResolutionRequest(value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single().variant, context)
        val media = network.mediaResponse
        network.mediaResponse = { _, _, _ -> throw UpnpException(NetworkFailure.AUTH_REQUIRED) }
        assertEquals(SourceResolution.Unavailable(ResolutionFailure.AUTH_REQUIRED), resolver(library).resolve(request))
        network.mediaResponse = media
        val descriptor = value(library.client.resolveStream(request)).descriptor as SourceDescriptor.DeviceResource
        network.mediaResponse = { _, headers, _ ->
            headers(UpnpMediaHeaders(4, "audio/flac", "\"changed\"", null))
            error("変更されたヘッダーで読出しを続けた")
        }
        assertFailure(NetworkFailure.STALE_RESPONSE, library.readSequential(descriptor) { _, _ -> error("changed") })

        network.mediaResponse = media
        val reopened = value(library.client.resolveStream(request)).descriptor as SourceDescriptor.DeviceResource
        var attempts = 0
        var delivered = 0
        network.mediaResponse = { _, headers, consume ->
            attempts++
            headers(UpnpMediaHeaders(4, "audio/flac", "\"first\"", null))
            consume(byteArrayOf(1, 2), 2)
            throw UpnpException(NetworkFailure.OFFLINE)
        }
        assertFailure(NetworkFailure.OFFLINE, library.readSequential(reopened) { _, count -> delivered += count })
        assertEquals(1, attempts)
        assertEquals(2, delivered)
        assertFailure(NetworkFailure.REFRESH_REQUIRED, library.readSequential(reopened) { _, _ -> error("released") })
    }

    @Test fun `取消後に届いたページも遷移後に届いた再生計画も採用しない`() = runBlocking {
        val library = openLibrary()
        val entered = CompletableDeferred<Unit>()
        val latePage = CompletableDeferred<Unit>()
        children = { _, offset, _ ->
            if (offset == 0) page(container("unpublished"), 1, 2)
            else withContext(NonCancellable) {
                entered.complete(Unit)
                latePage.await()
                page(container("late"), 1, 2)
            }
        }
        val listing = async { library.client.listDirectory(DirectoryRequest(library.rootDirectoryId)) }
        withTimeout(5_000) { entered.await() }
        listing.cancel()
        latePage.complete(Unit)
        listing.join()
        assertTrue(listing.isCancelled)

        children = { _, _, _ -> page(item("song"), 1, 1) }
        val request = ResolutionRequest(value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single().variant, context)
        val probe = CompletableDeferred<Unit>()
        val continueProbe = CompletableDeferred<Unit>()
        var current = context
        val media = network.mediaResponse
        network.mediaResponse = { uri, headers, consume ->
            probe.complete(Unit)
            continueProbe.await()
            media(uri, headers, consume)
        }
        val resolving = async { resolver(library) { current }.resolve(request) }
        withTimeout(5_000) { probe.await() }
        current = current.copy(transitionId = TransitionId("stopped"))
        continueProbe.complete(Unit)
        assertEquals(SourceResolution.Unavailable(ResolutionFailure.STALE_TRANSITION), resolving.await())
    }

    @Test fun `応答しないプローブをタイムアウトにする`() = runBlocking {
        val library = openLibrary(NetworkCalls(NetworkCallPolicy(operationTimeoutMs = 500, maxAttempts = 1)))
        val request = ResolutionRequest(value(library.client.listMedia(DirectoryRequest(library.rootDirectoryId))).single().variant, context)
        val started = CompletableDeferred<Unit>()
        network.mediaResponse = { _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val resolution = async { library.client.resolveStream(request) }
        withTimeout(5_000) { started.await() }
        assertFailure(NetworkFailure.TIMEOUT, resolution.await())
    }

    private suspend fun openLibrary(clientCalls: NetworkCalls = calls): UpnpLibrary {
        network.exchangeResponse = { uri, post ->
            when (uri.path) {
                "/upnp/device.xml" -> response(deviceXml(type = MEDIA_SERVER, service = CONTENT_DIRECTORY))
                "/upnp/transport.xml" -> response(browseScpd())
                "/control" -> {
                    assertEquals("$CONTENT_DIRECTORY#Browse", post?.soapAction)
                    val browse = parseUpnpXml(checkNotNull(post).body).element("Body")!!.children.single()
                    val id = browse.element("ObjectID", "")!!.text.toString()
                    assertEquals("*", browse.element("Filter", "")!!.text.toString())
                    assertEquals("", browse.element("SortCriteria", "")!!.text.toString())
                    val offset = browse.element("StartingIndex", "")!!.text.toString().toInt()
                    val count = browse.element("RequestedCount", "")!!.text.toString().toInt()
                    when (browse.element("BrowseFlag", "")!!.text.toString()) {
                        "BrowseMetadata" -> {
                            assertEquals(0, offset)
                            assertEquals(1, count)
                            metadata(id)
                        }
                        "BrowseDirectChildren" -> {
                            requested.add(offset to count)
                            children(id, offset, count)
                        }
                        else -> error("想定外の BrowseFlag")
                    }
                }
                else -> error("想定外の URI")
            }
        }
        network.mediaResponse = { _, headers, consume ->
            headers(UpnpMediaHeaders(4, "audio/flac", "\"first\"", null))
            consume("fLaC".toByteArray(), 4)
            4L
        }
        val control = UpnpControlPoint(network, calls)
        val device = value(control.load(value(control.manual(TEST_URL, setOf(MEDIA_SERVER)))))
        return UpnpLibrary(control, device, clientCalls)
    }

    private fun resolver(library: UpnpLibrary, current: () -> ResolutionContext = { context }) =
        SourceResolver(mapOf(AdapterKey(SourceKind.NETWORK, TargetKind.DEVICE) to NetworkLibrarySourceAdapter(library.client)), current)

    private fun item(id: String, uri: String = mediaUrl, parent: String = "0") =
        """<item id="${escape(id)}" parentID="${escape(parent)}" restricted="1">
           <dc:title>${escape(id)}</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class>
           <res protocolInfo="http-get:*:audio/flac:*" duration="1:02:03.456" size="4"
                sampleFrequency="96000" bitsPerSample="24" nrAudioChannels="2">${escape(uri)}</res></item>"""

    private fun container(id: String) =
        """<container id="${escape(id)}" parentID="0" restricted="1">
           <dc:title>${escape(id)}</dc:title><upnp:class>object.container</upnp:class></container>"""

    private fun page(objects: String, returned: Int, total: Int, update: Int = 1): UpnpResponse = browseResponse(
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
             xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
             $objects</DIDL-Lite>""", returned, total, update,
    )

    private fun browseResponse(didl: String, returned: Int, total: Int, update: Int = 1) = response(soapXml(
        "Browse", "<Result>${escape(didl)}</Result><NumberReturned>$returned</NumberReturned>" +
            "<TotalMatches>$total</TotalMatches><UpdateID>$update</UpdateID>", CONTENT_DIRECTORY,
    ))

    private fun browseScpd(): String {
        val arguments = mapOf(
            "in" to listOf("ObjectID", "BrowseFlag", "Filter", "StartingIndex", "RequestedCount", "SortCriteria"),
            "out" to listOf("Result", "NumberReturned", "TotalMatches", "UpdateID"),
        ).flatMap { (direction, names) ->
            names.map { "<argument><name>$it</name><direction>$direction</direction></argument>" }
        }.joinToString("")
        return """<scpd xmlns="$SERVICE_XML"><actionList><action><name>Browse</name>
                  <argumentList>$arguments</argumentList></action></actionList></scpd>"""
    }

    private fun missing() = response("""
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault>
          <detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode></UPnPError></detail>
        </s:Fault></s:Body></s:Envelope>
    """.trimIndent(), status = 500)

    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")

    private fun <T> value(result: NetworkResult<T>): T = (result as NetworkResult.Success).value

    private fun assertFailure(reason: NetworkFailure, result: NetworkResult<*>) =
        assertEquals(NetworkResult.Failure(reason), result)

}

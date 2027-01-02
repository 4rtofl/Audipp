package com.audipp.integrations.network.upnp

import com.audipp.integrations.network.NetworkFailure
import java.io.BufferedReader
import java.io.EOFException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.concurrent.thread

class UpnpHttpTest {
    @Test fun readsFixedChunkedAndCloseDelimitedResponses() {
        for ((headers, wireBody) in listOf(
            "Content-Length: 4\r\n" to "<x/>",
            "Transfer-Encoding: chunked\r\n" to "1\r\n<\r\n3;ext=1\r\nx/>\r\n0\r\nTrailer: ok\r\n\r\n",
            "" to "<x/>",
        )) {
            withResponse("HTTP/1.1 200 OK\r\n${headers}\r\n$wireBody") { peer ->
                val result = Socket().use { upnpHttp(it, peer, peer.location, null) }
                assertEquals(200, result.status)
                assertEquals("<x/>", result.body.toString(Charsets.UTF_8))
            }
        }
    }

    @Test fun sendsControlQueryAsPartOfTheRawRequestTarget() {
        withResponse("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n<x/>",
            requestLine = "POST /control?instance=1&mode=a%2Fb HTTP/1.1",
        ) { peer ->
            val uri = peer.resolve(peer.location, "/control?instance=1&mode=a%2Fb", allowQuery = true)
            val post = UpnpPost("$AV_TRANSPORT#Play", byteArrayOf())
            assertEquals(200, Socket().use { upnpHttp(it, peer, uri, post) }.status)
        }
    }

    @Test fun rejectsRedirectsAndAmbiguousOversizeOrTruncatedBodies() {
        for (reply in listOf(
            "HTTP/1.1 302 Found\r\nLocation: http://outside.example/\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: ${MAX_UPNP_XML_BYTES + 1}\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nxx",
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n<",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n200001\r\n",
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\n",
        )) {
            withResponse(reply) { peer ->
                val error = assertThrows(UpnpException::class.java) {
                    Socket().use { upnpHttp(it, peer, peer.location, null) }
                }
                assertEquals(NetworkFailure.INVALID_RESPONSE, error.failure)
            }
        }
    }

    @Test fun cancellationClosesABlockedBoundSocket() = runBlocking {
        ServerSocket(0, 1, loopback).use { server ->
            val received = kotlinx.coroutines.CompletableDeferred<Unit>()
            val serverTask = FutureTask {
                server.accept().use {
                    readRequest(it)
                    received.complete(Unit)
                    it.soTimeout = 2_000
                    it.getInputStream().read()
                }
            }
            thread(isDaemon = true) { serverTask.run() }
            val selected = peer(server)
            val request = async { cancellableUpnpIo({ Socket() }) { socket, _ -> upnpHttp(socket, selected, selected.location, null) } }
            kotlinx.coroutines.withTimeout(5_000) { received.await() }
            request.cancelAndJoin()
            assertEquals(-1, serverTask.get(2, SECONDS))
        }
    }

    @Test fun `媒体の到達確認は巨大な本文を待たず受信した範囲で終える`() {
        val reply = "HTTP/1.1 200 OK\r\nContent-Length: 5000000000\r\nContent-Type: audio/flac\r\n\r\nfLaC"
        withResponse(reply) { peer ->
            val count = Socket().use {
                upnpMediaHttp(it, peer, peer.location, { headers ->
                    assertEquals(5_000_000_000L, headers.length)
                    assertEquals("audio/flac", headers.contentType)
                }) { buffer, read ->
                    assertEquals("fLaC", String(buffer, 0, read, Charsets.US_ASCII))
                    false
                }
            }
            assertEquals(4L, count)
        }
    }

    @Test fun `媒体の分割転送と途中終了を区別し移動先と認証要求は読まない`() {
        withResponse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nfL\r\n2\r\naC\r\n0\r\n\r\n") { peer ->
            val audio = StringBuilder()
            assertEquals(4L, Socket().use {
                upnpMediaHttp(it, peer, peer.location, {}) { buffer, size ->
                    audio.append(String(buffer, 0, size, Charsets.US_ASCII))
                    true
                }
            })
            assertEquals("fLaC", audio.toString())
        }
        withResponse("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nfLaC") { peer ->
            assertThrows(EOFException::class.java) {
                Socket().use { upnpMediaHttp(it, peer, peer.location, {}) { _, _ -> true } }
            }
        }
        for ((status, reason) in listOf(
            "302 Found" to NetworkFailure.INVALID_RESPONSE,
            "401 Unauthorized" to NetworkFailure.AUTH_REQUIRED,
            "403 Forbidden" to NetworkFailure.AUTH_REQUIRED,
            "404 Not Found" to NetworkFailure.MISSING,
        )) {
            withResponse("HTTP/1.1 $status\r\nLocation: http://outside.example/\r\n\r\n") { peer ->
                val error = assertThrows(UpnpException::class.java) {
                    Socket().use {
                        upnpMediaHttp(it, peer, peer.location, { error("想定外の媒体ヘッダー") }) { _, _ ->
                            error("想定外の媒体本文")
                        }
                    }
                }
                assertEquals(reason, error.failure)
            }
        }
    }

    private fun withResponse(
        reply: String,
        requestLine: String = "GET /device.xml HTTP/1.1",
        block: (UpnpPeer) -> Unit,
    ) {
        ServerSocket(0, 1, loopback).use { server ->
            val serverTask = FutureTask {
                server.accept().use {
                    readRequest(it, requestLine)
                    it.getOutputStream().write(reply.toByteArray(Charsets.US_ASCII))
                }
            }
            thread(isDaemon = true) { serverTask.run() }
            block(peer(server))
            serverTask.get(3, SECONDS)
        }
    }

    private fun readRequest(socket: Socket, requestLine: String = "GET /device.xml HTTP/1.1") {
        socket.soTimeout = 3_000
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
        assertEquals(requestLine, reader.readLine())
        while (reader.readLine().orEmpty().isNotEmpty()) Unit
    }

    private fun peer(server: ServerSocket) =
        UpnpPeer(URI("http://renderer.example:${server.localPort}/device.xml"), loopback)

    private companion object {
        val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}

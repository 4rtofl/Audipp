package com.audipp.integrations.network.mpd

import com.audipp.integrations.network.NetworkCallPolicy
import com.audipp.integrations.network.NetworkEndpoint
import com.audipp.integrations.network.NetworkFailure
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val greeting = Regex("OK MPD \\d+\\.\\d+\\.\\d+")
private const val MAX_PASSWORD_BYTES = 1024

/**
 * One TCP connection with one request in flight. Cancelling a request closes the socket, because the
 * reply of an abandoned request would otherwise be read as the answer of the next one.
 */
internal class MpdConnection private constructor(private val socket: Socket) : Closeable {
    private val input = BufferedInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
    private val requests = Mutex()
    val isClosed: Boolean get() = socket.isClosed

    suspend fun request(command: ByteArray, length: Int = command.size): MpdReply = request(command, length) { it }

    /**
     * [handle] runs before the next request may start, so what a reply changes is applied in the order
     * MPD answered; a slow handler can never be overtaken by a newer reply.
     */
    suspend fun <T> request(command: ByteArray, length: Int = command.size, handle: (MpdReply) -> T): T =
        requests.withLock {
            socketIo(socket) {
                val reply = exchange(command, length)
                reply.ack?.let { throw MpdFailure(ackFailure(it)) }
                handle(reply)
            }
        }

    private fun exchange(command: ByteArray, length: Int): MpdReply = try {
        output.write(command, 0, length)
        output.flush()
        readMpdReply(input)
    } catch (error: Throwable) {
        close()
        throw error.asMpd()
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
            // The connection is being abandoned; there is nothing left to release.
        }
    }

    companion object {
        suspend fun open(endpoint: NetworkEndpoint, policy: NetworkCallPolicy, password: ByteArray?): MpdConnection {
            val socket = Socket(Proxy.NO_PROXY)
            try {
                val connection = socketIo(socket) {
                    val uri = URI(endpoint.uri)
                    socket.connect(InetSocketAddress(uri.host, if (uri.port == -1) MPD_DEFAULT_PORT else uri.port), policy.connectTimeoutMs.toInt())
                    socket.soTimeout = policy.operationTimeoutMs.toInt()
                    MpdConnection(socket).also(::verifyGreeting)
                }
                password?.let { connection.authenticate(it) }
                return connection
            } catch (error: Throwable) {
                try {
                    socket.close()
                } catch (_: IOException) {
                    // Already closed by cancellation.
                }
                throw error.asMpd()
            }
        }

        private fun verifyGreeting(connection: MpdConnection) {
            if (!greeting.matches(readMpdLine(connection.input))) throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
        }
    }

    // The password is encoded straight into one buffer so that it can be wiped; no String copy is made.
    private suspend fun authenticate(password: ByteArray) {
        if (password.size > MAX_PASSWORD_BYTES) throw MpdFailure(NetworkFailure.INVALID_INPUT)
        val prefix = "password \"".toByteArray()
        val command = ByteArray(prefix.size + password.size * 2 + 2)
        try {
            prefix.copyInto(command)
            var size = prefix.size
            for (byte in password) {
                if (byte in 0..31 || byte.toInt() == 127) throw MpdFailure(NetworkFailure.INVALID_INPUT)
                if (byte == '"'.code.toByte() || byte == '\\'.code.toByte()) command[size++] = '\\'.code.toByte()
                command[size++] = byte
            }
            command[size++] = '"'.code.toByte()
            command[size++] = '\n'.code.toByte()
            request(command, size)
        } finally {
            command.fill(0)
        }
    }
}

private suspend fun <T> socketIo(socket: Socket, block: () -> T): T = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            try {
                socket.close()
            } catch (_: IOException) {
                // The cancelled request no longer owns the socket.
            }
        }
        continuation.resumeWith(runCatching(block))
    }
}

private fun Throwable.asMpd(): Throwable = when (this) {
    is MpdFailure, is CancellationException -> this
    is SocketTimeoutException -> MpdFailure(NetworkFailure.TIMEOUT)
    is IOException -> MpdFailure(NetworkFailure.OFFLINE)
    else -> this
}

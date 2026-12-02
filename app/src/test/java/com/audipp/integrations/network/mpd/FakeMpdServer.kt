package com.audipp.integrations.network.mpd

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

internal val allMpdCommands = setOf(
    "commands", "status", "play", "pause", "stop", "seekcur", "setvol", "idle", "clear", "addid", "playlistinfo",
)

/** A loopback MPD that decodes quoted arguments the way MPD does and records every request line it receives. */
internal class FakeMpdServer(
    @Volatile var commands: Set<String> = allMpdCommands,
    @Volatile var password: String? = null,
    private val greeting: String = "OK MPD 0.23.5\n",
) : Closeable {
    class Song(val id: Int, val uri: String)
    private class Ack(val code: Int) : Exception()

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val connectionCount = AtomicInteger()
    private val monitor = Any()
    private var changes = 0
    private var nextId = 1

    val port get() = server.localPort
    val connections get() = connectionCount.get()

    /** (connection number, raw request line) in arrival order. */
    val log = CopyOnWriteArrayList<Pair<Int, String>>()
    val closedConnections = CopyOnWriteArrayList<Int>()
    val queue = CopyOnWriteArrayList<Song>()
    @Volatile var version = 1L
    @Volatile var state = "stop"
    @Volatile var ignorePlay = false
    @Volatile var oversizedStatus = false
    /** New connections are held (before their greeting) until this opens. */
    @Volatile var acceptGate: CountDownLatch? = null
    /** The reply of the next command list is computed, then held until this opens. */
    @Volatile var holdListReply: CountDownLatch? = null
    val rejections = ConcurrentHashMap<String, Int>()
    val stalled = ConcurrentHashMap.newKeySet<String>()

    init {
        Thread({
            try {
                while (true) {
                    val socket = server.accept()
                    sockets += socket
                    val number = connectionCount.incrementAndGet()
                    Thread({ serve(socket, number) }, "fake-mpd-$number").apply { isDaemon = true }.start()
                }
            } catch (_: IOException) {
                // Closed by the test.
            }
        }, "fake-mpd-accept").apply { isDaemon = true }.start()
    }

    fun requests(name: String) = log.filter { it.second.substringBefore(' ') == name }

    fun addSong(uri: String) = synchronized(monitor) {
        queue += Song(nextId++, uri)
        version++
        changes++
    }

    /** A server restart that happens to renumber the queue to the same playlist version. */
    fun restart(uri: String, sameVersion: Long) = synchronized(monitor) {
        queue.clear()
        queue += Song(nextId++, uri)
        version = sameVersion
        changes++
    }

    /** Closes one connection by its number, as a network fault that hits only that socket. */
    fun dropConnection(number: Int) { try { sockets[number - 1].close() } catch (_: IOException) {} }

    fun dropConnections() = sockets.forEach { try { it.close() } catch (_: IOException) {} }

    override fun close() {
        server.close()
        dropConnections()
    }

    private fun serve(socket: Socket, number: Int) {
        try {
            val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val output = socket.getOutputStream()
            acceptGate?.await()
            // Like MPD, a connection is told about every change since it was made, even while it is not idle.
            var delivered = synchronized(monitor) { changes }
            fun send(text: String) { output.write(text.toByteArray(Charsets.UTF_8)); output.flush() }
            send(greeting)
            var authenticated = password == null
            var list: MutableList<List<String>>? = null
            while (true) {
                val line = input.readLine() ?: break
                log += number to line
                val tokens = tokens(line)
                if (tokens.first() in stalled) {
                    while (input.read() >= 0) { /* never answer; wait for the client to give up */ }
                    break
                }
                try {
                    when {
                        tokens.first() == "command_list_begin" -> list = mutableListOf()
                        tokens.first() == "command_list_end" -> {
                            val body = StringBuilder()
                            list!!.forEachIndexed { index, command ->
                                try { body.append(execute(command, authenticated)) } catch (ack: Ack) {
                                    throw Ack(ack.code).also { send("ACK [${ack.code}@$index] {${command[0]}} rejected\n") }
                                }
                            }
                            list = null
                            holdListReply?.await()
                            send(body.toString() + "OK\n")
                        }
                        list != null -> list.add(tokens)
                        tokens.first() == "password" -> {
                            if (tokens.getOrNull(1) != password) throw Ack(3)
                            authenticated = true
                            send("OK\n")
                        }
                        tokens.first() == "idle" -> {
                            if (!authenticated || "idle" !in commands) throw Ack(4)
                            var closed = false
                            socket.soTimeout = 50
                            while (!closed && synchronized(monitor) { changes } == delivered) {
                                try { closed = input.read() < 0 } catch (_: SocketTimeoutException) { /* still waiting */ }
                            }
                            socket.soTimeout = 0
                            if (closed) break
                            delivered = synchronized(monitor) { changes }
                            send("changed: playlist\nOK\n")
                        }
                        else -> send(execute(tokens, authenticated) + "OK\n")
                    }
                } catch (ack: Ack) {
                    // A list has already reported its own rejection.
                    if (list == null) send("ACK [${ack.code}@0] {${tokens[0]}} rejected\n")
                    list = null
                }
            }
        } catch (_: IOException) {
            // The client or the test closed the connection.
        } finally {
            closedConnections += number
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private fun execute(tokens: List<String>, authenticated: Boolean): String {
        val name = tokens.first()
        if (!authenticated && name != "commands") throw Ack(4)
        rejections[name]?.let { throw Ack(it) }
        if (name !in commands) throw Ack(5)
        return synchronized(monitor) {
            when (name) {
                "commands" -> commands.joinToString("") { "command: $it\n" }
                "status" -> if (oversizedStatus) "x".repeat(9000) + ": y\n" else status()
                "play" -> { if (!ignorePlay && queue.isNotEmpty()) state = "play"; "" }
                "pause" -> { state = if (tokens[1] == "1") "pause" else "play"; "" }
                "stop" -> { state = "stop"; "" }
                "seekcur", "setvol" -> ""
                "clear" -> { queue.clear(); version++; changes++; "" }
                "addid" -> {
                    val song = Song(nextId++, tokens[1])
                    queue += song
                    version++; changes++
                    "Id: ${song.id}\n"
                }
                "playlistinfo" -> queue.mapIndexed { index, song ->
                    "file: ${song.uri}\nLast-Modified: 2026-12-01T00:00:00Z\nTitle: t$index\nPos: $index\nId: ${song.id}\n"
                }.joinToString("")
                else -> throw Ack(5)
            }
        }
    }

    private fun status() = buildString {
        append("volume: 50\nplaylist: $version\nplaylistlength: ${queue.size}\nstate: $state\n")
        if (state != "stop" && queue.isNotEmpty()) append("song: 0\nsongid: ${queue.first().id}\nelapsed: 1.500\n")
    }

    // MPD's tokenizer: bare words, or double quotes in which a backslash escapes the next character.
    private fun tokens(line: String): List<String> {
        val result = mutableListOf<String>()
        var index = 0
        while (index < line.length) {
            if (line[index] == ' ') { index++; continue }
            if (line[index] == '"') {
                index++
                val word = StringBuilder()
                while (line[index] != '"') {
                    if (line[index] == '\\') index++
                    word.append(line[index++])
                }
                index++
                result += word.toString()
            } else {
                val start = index
                while (index < line.length && line[index] != ' ') index++
                result += line.substring(start, index)
            }
        }
        return result
    }
}

package com.audipp.integrations.network.mpd

import com.audipp.integrations.network.CommandReceipt
import com.audipp.integrations.network.NetworkCallPolicy
import com.audipp.integrations.network.NetworkFailure
import com.audipp.integrations.network.NetworkProtocol
import com.audipp.integrations.network.NetworkResult
import com.audipp.integrations.network.RendererAction
import com.audipp.integrations.network.RendererAdapter
import com.audipp.integrations.network.RendererCapabilities
import com.audipp.integrations.network.RendererCommand
import com.audipp.integrations.network.RendererDevice
import com.audipp.integrations.network.RendererObservation
import com.audipp.integrations.network.RendererPhase
import kotlin.math.roundToInt

private const val MAX_QUEUE_SONGS = 1000
private const val MAX_SONG_URI_CHARS = 8192

private val requiredCommands = mapOf(
    RendererAction.PLAY to setOf("play"),
    RendererAction.PAUSE to setOf("pause"),
    RendererAction.STOP to setOf("stop"),
    RendererAction.SEEK to setOf("seekcur"),
    RendererAction.SET_VOLUME to setOf("setvol"),
    RendererAction.SET_RESOURCE to setOf("clear", "addid", "status"),
)

internal class MpdQueueSong(val id: Int, val position: Int, val uri: String) {
    override fun toString() = "MpdQueueSong(redacted)"
}

/** The MPD queue as read in one atomic command list. [version] is MPD's playlist version. */
internal class MpdQueue(val version: Long, val songs: List<MpdQueueSong>, val currentSongId: Int?) {
    override fun toString() = "MpdQueue(redacted)"
}

private class MpdStatus(val playlist: Long, val length: Int?, val phase: RendererPhase, val positionMs: Long?, val songId: Int?)

private fun MpdReply.status(): MpdStatus {
    val playlist = value("playlist")?.toLongOrNull()?.takeIf { it >= 0 } ?: throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
    val phase = when (value("state")) {
        "play" -> RendererPhase.PLAYING
        "pause" -> RendererPhase.PAUSED
        "stop" -> RendererPhase.STOPPED
        else -> RendererPhase.UNKNOWN
    }
    val position = value("elapsed")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.let { (it * 1000).toLong() }
    return MpdStatus(playlist, value("playlistlength")?.toIntOrNull(), phase, position, value("songid")?.toIntOrNull())
}

private class Links(val control: MpdConnection) {
    @Volatile var commands: Set<String>? = null
    var idle: MpdConnection? = null

    fun close() {
        control.close()
        idle?.close()
    }
}

/**
 * Controls one user-chosen MPD server. Requests go through a control connection and `idle` waits on a
 * separate one, so a long wait never blocks a command. Connections are opened only by [connect]: after a
 * loss the adapter reports OFFLINE until the owner reconnects explicitly, and it never targets another
 * endpoint than [device].
 *
 * Queue baseline: [syncedQueue] is the playlist version Audipp last read or wrote itself on the current
 * connection. Any other version means somebody else changed the queue ([resyncRequired]). A new connection
 * starts without a baseline, because playlist versions are only comparable within one server run (MPD
 * restarts renumber them), so every reconnect requires a resync.
 */
internal class MpdRendererAdapter(
    private val device: RendererDevice,
    private val policy: NetworkCallPolicy = NetworkCallPolicy(),
) : RendererAdapter {
    init { require(device.endpoint.protocol == NetworkProtocol.MPD) }

    private val lock = Any()
    private var links: Links? = null
    private var sequence = 0L
    private var generation = 0L
    private var syncedQueue: Long? = null
    private var observedQueue: Long? = null

    val resyncRequired: Boolean get() = synchronized(lock) { observedQueue != null && observedQueue != syncedQueue }

    override suspend fun discover(limit: Int): NetworkResult<List<RendererDevice>> = NetworkResult.Success(listOf(device).take(limit))

    override suspend fun connect(device: RendererDevice, credential: ByteArray?): NetworkResult<String> {
        if (!isConfigured(device)) return NetworkResult.Failure(NetworkFailure.INVALID_INPUT)
        var previous: Links?
        val token = synchronized(lock) {
            previous = links
            links = null
            observedQueue = null
            syncedQueue = null
            ++generation
        }
        previous?.close()
        return try {
            val opened = Links(MpdConnection.open(device.endpoint, policy, credential))
            // A disconnect or a newer connect while this one was opening has already superseded it.
            val adopted = synchronized(lock) { (generation == token).also { if (it) links = opened } }
            if (adopted) NetworkResult.Success(device.id) else {
                opened.close()
                NetworkResult.Failure(NetworkFailure.STALE_RESPONSE)
            }
        } catch (failure: MpdFailure) {
            NetworkResult.Failure(failure.reason)
        }
    }

    override suspend fun getCapabilities(device: RendererDevice, credential: ByteArray?): NetworkResult<RendererCapabilities> =
        useLinks(device) { current ->
            val commands = current.control.request(mpdCommand("commands")).values("command").toSet()
            current.commands = commands
            RendererCapabilities(
                actions = requiredCommands.filterValues { commands.containsAll(it) }.keys,
                canObserveState = "status" in commands,
                independentQueue = true,
            )
        }

    override suspend fun sendCommand(
        device: RendererDevice,
        command: RendererCommand,
        credential: ByteArray?,
    ): NetworkResult<CommandReceipt> = useLinks(device) { current ->
        if (current.commands.orEmpty().containsAll(requiredCommands.getValue(command.action)).not()) {
            throw MpdFailure(NetworkFailure.UNSUPPORTED)
        }
        when (command) {
            RendererCommand.Play -> current.control.request(mpdCommand("play"))
            RendererCommand.Pause -> current.control.request(mpdCommand("pause", "1"))
            RendererCommand.Stop -> current.control.request(mpdCommand("stop"))
            is RendererCommand.Seek ->
                current.control.request(mpdCommand("seekcur", "${command.positionMs / 1000}.${(command.positionMs % 1000).toString().padStart(3, '0')}"))
            is RendererCommand.SetVolume -> current.control.request(mpdCommand("setvol", (command.remoteVolume * 100).roundToInt().toString()))
            is RendererCommand.SetResource -> replaceQueue(current, command.resource.uri)
        }
        CommandReceipt.ACKNOWLEDGED
    }

    // One list: MPD runs it without interleaving other clients, so the status in it describes the queue we made.
    // The list is not transactional; a rejection after `clear` leaves the queue empty and the version moved,
    // which the next observation reports as a change instead of hiding it.
    private suspend fun replaceQueue(current: Links, uri: String) {
        current.control.request(mpdList(mpdCommand("clear"), mpdCommand("addid", uri), mpdCommand("status"))) { reply ->
            val status = reply.status()
            if (reply.value("Id")?.toIntOrNull() == null || status.length != 1) throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
            adopt(current, status.playlist, ownWrite = true) {}
        }
    }

    // Runs inside the request, so versions are taken in the order MPD answered. A connection that has
    // been replaced meanwhile must not touch the baseline of the new one.
    private fun <T> adopt(current: Links, version: Long, ownWrite: Boolean, build: () -> T): T = synchronized(lock) {
        if (links !== current) throw MpdFailure(NetworkFailure.STALE_RESPONSE)
        observedQueue = version
        if (ownWrite) syncedQueue = version
        build()
    }

    override suspend fun observeState(device: RendererDevice, credential: ByteArray?): NetworkResult<RendererObservation> =
        useLinks(device) { current ->
            if ("status" !in current.commands.orEmpty()) throw MpdFailure(NetworkFailure.UNSUPPORTED)
            current.control.request(mpdCommand("status")) { reply ->
                val status = reply.status()
                adopt(current, status.playlist, ownWrite = false) {
                    RendererObservation(device.id, ++sequence, status.phase, status.positionMs)
                }
            }
        }

    /** Reads the queue and adopts its version as the new baseline. Audipp's own order is never written back. */
    suspend fun readQueue(device: RendererDevice): NetworkResult<MpdQueue> = useLinks(device) { current ->
        if (!current.commands.orEmpty().containsAll(setOf("status", "playlistinfo"))) throw MpdFailure(NetworkFailure.UNSUPPORTED)
        current.control.request(mpdList(mpdCommand("status"), mpdCommand("playlistinfo", "0:$MAX_QUEUE_SONGS"))) { reply ->
            val firstSong = reply.pairs.indexOfFirst { it.first == "file" }.takeIf { it >= 0 } ?: reply.pairs.size
            val status = MpdReply(reply.pairs.subList(0, firstSong)).status()
            if ((status.length ?: 0) > MAX_QUEUE_SONGS) throw MpdFailure(NetworkFailure.DIRECTORY_LIMIT_EXCEEDED)
            val songs = parseSongs(reply.pairs.subList(firstSong, reply.pairs.size))
            if (songs.size != status.length || songs.indices.any { songs[it].position != it } ||
                songs.map { it.id }.distinct().size != songs.size || status.songId?.let { id -> songs.none { it.id == id } } == true
            ) throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
            adopt(current, status.playlist, ownWrite = true) { MpdQueue(status.playlist, songs, status.songId) }
        }
    }

    private fun parseSongs(pairs: List<Pair<String, String>>): List<MpdQueueSong> {
        val songs = ArrayList<MpdQueueSong>()
        var uri: String? = null
        var position: Int? = null
        var id: Int? = null
        fun finish() {
            val file = uri ?: return
            if (file.length > MAX_SONG_URI_CHARS || file.any { it.isISOControl() } || position == null || id == null) {
                throw MpdFailure(NetworkFailure.INVALID_RESPONSE)
            }
            songs += MpdQueueSong(id!!, position!!, file)
        }
        for ((key, value) in pairs) when (key) {
            "file" -> { finish(); uri = value; position = null; id = null }
            "Pos" -> position = value.toIntOrNull()
            "Id" -> id = value.toIntOrNull()
        }
        finish()
        return songs
    }

    /**
     * Opens the idle connection if there is none. The credential is read only here. MPD queues the changes of
     * a connection from the moment it exists, even while it is not idling, so the owner observes after this
     * and before [awaitChange]: nothing between the observation and the wait is lost.
     */
    suspend fun openIdle(device: RendererDevice, credential: ByteArray?): NetworkResult<Unit> = useLinks(device) { current ->
        if ("idle" !in current.commands.orEmpty()) throw MpdFailure(NetworkFailure.UNSUPPORTED)
        if (synchronized(lock) { current.idle } == null) {
            val opened = MpdConnection.open(device.endpoint, policy, credential)
            val adopted = synchronized(lock) { (links === current && current.idle == null).also { if (it) current.idle = opened } }
            if (!adopted) {
                opened.close()
                throw MpdFailure(NetworkFailure.STALE_RESPONSE)
            }
        }
    }

    /**
     * Waits on the idle connection until the queue or the player changes. TIMEOUT means "nothing changed in
     * this window": the waiting connection is dropped (its state is unknown) and reopened by [openIdle].
     */
    suspend fun awaitChange(device: RendererDevice): NetworkResult<Set<String>> = useLinks(device) { current ->
        val idle = synchronized(lock) { current.idle } ?: throw MpdFailure(NetworkFailure.OFFLINE)
        try {
            idle.request(mpdCommand("idle", "playlist", "player")).values("changed").toSet()
        } finally {
            if (idle.isClosed) synchronized(lock) { if (current.idle === idle) current.idle = null }
        }
    }

    /** Closes the idle connection only; the control connection stays. */
    fun closeIdle(device: RendererDevice) {
        if (!isConfigured(device)) return
        val idle = synchronized(lock) {
            val current = links
            current?.idle.also { current?.idle = null }
        }
        idle?.close()
    }

    override suspend fun disconnect(device: RendererDevice): NetworkResult<Unit> {
        if (!isConfigured(device)) return NetworkResult.Failure(NetworkFailure.INVALID_INPUT)
        closeLinks()
        return NetworkResult.Success(Unit)
    }

    /** Closes both connections, and supersedes a [connect] that is still opening. */
    fun closeLinks() {
        var previous: Links?
        synchronized(lock) {
            previous = links
            links = null
            generation++
        }
        previous?.close()
    }

    private fun isConfigured(candidate: RendererDevice) = candidate.id == device.id &&
        candidate.endpoint.protocol == device.endpoint.protocol && candidate.endpoint.uri == device.endpoint.uri

    // A result is adopted only while the connection it came from is still the current one.
    private suspend fun <T> useLinks(candidate: RendererDevice, operation: suspend (Links) -> T): NetworkResult<T> {
        if (!isConfigured(candidate)) return NetworkResult.Failure(NetworkFailure.INVALID_INPUT)
        val current = synchronized(lock) { links } ?: return NetworkResult.Failure(NetworkFailure.OFFLINE)
        val result = try {
            NetworkResult.Success(operation(current))
        } catch (failure: MpdFailure) {
            NetworkResult.Failure(failure.reason)
        }
        return if (synchronized(lock) { links === current }) result else NetworkResult.Failure(NetworkFailure.STALE_RESPONSE)
    }
}

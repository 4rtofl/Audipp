package com.audipp.integrations.network.mpd

import com.audipp.domain.model.TransitionId
import com.audipp.integrations.network.CommandReceipt
import com.audipp.integrations.network.NetworkCallPolicy
import com.audipp.integrations.network.NetworkCalls
import com.audipp.integrations.network.NetworkEndpoint
import com.audipp.integrations.network.NetworkFailure
import com.audipp.integrations.network.NetworkProtocol
import com.audipp.integrations.network.NetworkResult
import com.audipp.integrations.network.RendererAction
import com.audipp.integrations.network.RendererCommand
import com.audipp.integrations.network.RendererConnection
import com.audipp.integrations.network.RendererDevice
import com.audipp.integrations.network.RendererPhase
import com.audipp.playback.source.PlaybackTarget
import com.audipp.playback.source.ResolutionContext
import com.audipp.playback.source.SourceDescriptor
import com.audipp.playback.source.TargetKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MpdRendererTest {
    private val servers = mutableListOf<FakeMpdServer>()
    private val policy = NetworkCallPolicy(operationTimeoutMs = 300, connectTimeoutMs = 300, maxAttempts = 1, initialBackoffMs = 1, maxBackoffMs = 2)
    private var context = ResolutionContext(PlaybackTarget("mpd-room", TargetKind.RENDERER), 1, TransitionId("play-1"))

    @After fun closeServers() = servers.forEach { it.close() }

    private fun server(configure: FakeMpdServer.() -> Unit = {}): FakeMpdServer =
        FakeMpdServer().apply(configure).also { servers += it }

    private fun FakeMpdServer.device(id: String = "mpd-room") =
        RendererDevice(id, NetworkEndpoint(NetworkProtocol.MPD, "mpd://127.0.0.1:$port"), Long.MAX_VALUE)

    private fun FakeMpdServer.session(policy: NetworkCallPolicy = this@MpdRendererTest.policy): Pair<MpdRendererAdapter, MpdRendererSession> {
        val device = device()
        val adapter = MpdRendererAdapter(device, policy)
        return adapter to MpdRendererSession(adapter, device, context, { context }, NetworkCalls(policy))
    }

    // Long enough that only cancellation, not a socket timeout, can close a waiting connection.
    private val retrying = NetworkCallPolicy(operationTimeoutMs = 300, connectTimeoutMs = 300, maxAttempts = 3, initialBackoffMs = 1, maxBackoffMs = 2)
    private val patient = NetworkCallPolicy(operationTimeoutMs = 10_000, connectTimeoutMs = 10_000, maxAttempts = 1)

    private fun resource(uri: String) = RendererCommand.SetResource(
        SourceDescriptor.RendererResource(uri, "mpd-room", 1, reachabilityConfirmed = true),
    )

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(10) }

    private fun <T> NetworkResult<T>.value(): T = (this as NetworkResult.Success<T>).value
    private fun NetworkResult<*>.failure(): NetworkFailure = (this as NetworkResult.Failure).reason

    @Test fun capabilitiesComeFromTheGreetingAndCommandsAndUnsupportedCommandsAreNeverSent() = runBlocking {
        val fake = server { commands = allMpdCommands - "seekcur" }
        val (_, session) = fake.session()
        assertTrue(session.connect() is NetworkResult.Success)
        val capabilities = session.state.value.capabilities!!
        assertEquals(setOf(RendererAction.PLAY, RendererAction.PAUSE, RendererAction.STOP, RendererAction.SET_VOLUME, RendererAction.SET_RESOURCE), capabilities.actions)
        assertTrue(capabilities.canObserveState && capabilities.independentQueue)

        assertEquals(NetworkFailure.UNSUPPORTED, session.sendCommand(RendererCommand.Seek(90_500)).failure())
        assertTrue(fake.requests("seekcur").isEmpty())
    }

    @Test fun aServerThatDoesNotGreetAsMpdIsRejectedAndItsConnectionClosed() = runBlocking {
        val fake = FakeMpdServer(greeting = "HTTP/1.1 400 Bad Request\n").also { servers += it }
        val (_, session) = fake.session()
        assertEquals(NetworkFailure.INVALID_RESPONSE, session.connect().failure())
        eventually { fake.closedConnections.size == 1 }
        assertNull(session.state.value.capabilities)
    }

    @Test fun anAcceptedCommandIsNotReportedAsPlayback() = runBlocking {
        val fake = server { ignorePlay = true }
        val (_, session) = fake.session()
        session.connect()
        assertEquals(CommandReceipt.ACKNOWLEDGED, session.sendCommand(RendererCommand.Play).value())
        assertEquals(RendererPhase.STOPPED, session.state.value.observation?.phase)

        fake.ignorePlay = false
        session.sendCommand(RendererCommand.Play)
        assertEquals(RendererPhase.STOPPED, session.state.value.observation?.phase)
        fake.addSong("http://nas.test/a.flac")
        session.sendCommand(RendererCommand.Play)
        assertEquals(RendererPhase.PLAYING, session.state.value.observation?.phase)
        assertEquals(1_500L, session.state.value.observation?.positionMs)
    }

    @Test fun controlAndIdleUseSeparateConnectionsAndCancellingClosesTheIdleSocket() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(patient)
        session.connect()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }
        val idleConnection = fake.requests("idle").first().first
        // The control connection stays usable while the idle connection waits.
        assertTrue(session.observe() is NetworkResult.Success)
        assertEquals(setOf(1), fake.requests("status").map { it.first }.toSet())
        assertEquals(2, idleConnection)

        assertFalse(idleConnection in fake.closedConnections)
        watching.cancelAndJoin()
        eventually { idleConnection in fake.closedConnections }
    }

    @Test fun anExternalQueueChangeWhileWatchingRequestsAResyncAndReadingItClearsIt() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        // Audipp has not read this queue yet.
        assertTrue(session.state.value.requiresQueueResync)
        assertEquals(0, session.readQueue().value().songs.size)
        assertFalse(session.state.value.requiresQueueResync)

        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }
        fake.addSong("http://nas.test/outside.flac")
        eventually { session.state.value.requiresQueueResync }

        val queue = session.readQueue().value()
        assertEquals(listOf("http://nas.test/outside.flac"), queue.songs.map { it.uri })
        assertFalse(session.state.value.requiresQueueResync)
        watching.cancelAndJoin()
    }

    @Test fun theQueueAudippWritesItselfIsNotReportedAsAnExternalChange() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        session.readQueue()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }

        val before = fake.requests("status").size
        assertEquals(CommandReceipt.ACKNOWLEDGED, session.sendCommand(resource("http://nas.test/mine.flac")).value())
        // The list's own status, the observation after the command, and the watch woken by the change.
        eventually { fake.requests("status").size >= before + 3 }
        delay(100)
        assertFalse(session.state.value.requiresQueueResync)
        assertEquals(listOf("http://nas.test/mine.flac"), fake.queue.map { it.uri })
        watching.cancelAndJoin()
    }

    @Test fun aLostConnectionIsNotReopenedAutomaticallyAndAQueueChangedMeanwhileIsFoundAfterReconnecting() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        session.readQueue()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }

        fake.dropConnections()
        fake.addSong("http://nas.test/while-away.flac")
        watching.join()
        // A watch that ended because the server went away says so, instead of staying CONNECTED.
        assertEquals(RendererConnection.OFFLINE, session.state.value.connection)
        val connectionsAfterLoss = fake.connections
        assertEquals(NetworkFailure.OFFLINE, session.observe().failure())
        assertEquals(connectionsAfterLoss, fake.connections)

        assertTrue(session.connect() is NetworkResult.Success)
        assertTrue(session.state.value.requiresQueueResync)
        assertEquals(1, session.readQueue().value().songs.size)
        assertFalse(session.state.value.requiresQueueResync)
    }

    @Test fun aQuietIdleWindowEndsInATimeoutThatIsObservedAgainWithoutBeingTakenAsAChange() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        session.readQueue()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").size >= 2 }
        // Each quiet window drops the waiting socket and opens a new one, with a fresh status in between.
        assertEquals(2, fake.requests("idle").map { it.first }.toSet().size)
        assertTrue(fake.requests("status").size >= 3)
        assertFalse(session.state.value.requiresQueueResync)
        assertTrue(watching.isActive)

        fake.addSong("http://nas.test/after-quiet.flac")
        eventually { session.state.value.requiresQueueResync }
        watching.cancelAndJoin()
    }

    @Test fun watchingEndsWhenTheOutputChanges() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }
        context = ResolutionContext(PlaybackTarget("phone", TargetKind.DEVICE), 2, TransitionId("play-2"))
        withTimeout(5_000) { watching.join() }
        assertEquals(NetworkFailure.STALE_RESPONSE, session.readQueue().failure())
    }

    @Test fun idleThatTheServerDoesNotOfferIsReportedNotAssumed() = runBlocking {
        val fake = server { commands = allMpdCommands - "idle" }
        val (adapter, session) = fake.session()
        session.connect()
        assertEquals(NetworkFailure.UNSUPPORTED, adapter.openIdle(fake.device(), null).failure())
        withTimeout(5_000) { session.watch() }
        assertTrue(fake.requests("idle").isEmpty())
    }

    @Test fun aTimedOutCommandIsNotResentNorTakenAsSuccess() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.stalled += "pause"
        assertEquals(NetworkFailure.TIMEOUT, session.sendCommand(RendererCommand.Pause).failure())
        assertEquals(CommandReceipt.UNCONFIRMED, session.state.value.commandReceipt)
        assertEquals(1, fake.requests("pause").size)
        // The desynchronised connection is closed, not reused for the next request.
        eventually { 1 in fake.closedConnections }
        assertEquals(NetworkFailure.OFFLINE, session.observe().failure())
        assertEquals(1, fake.requests("pause").size)
    }

    @Test fun aReplyFromAReplacedConnectionIsNotAdopted() = runBlocking {
        val fake = server()
        val device = fake.device()
        val adapter = MpdRendererAdapter(device, policy)
        adapter.connect(device, null)
        adapter.getCapabilities(device, null)
        fake.stalled += "status"
        val late = async(Dispatchers.Default) { adapter.observeState(device, null) }
        eventually { fake.requests("status").isNotEmpty() }
        // Reconnecting closes the old connection; whatever the old request ends with must not be taken as current.
        fake.stalled -= "status"
        assertEquals("mpd-room", adapter.connect(device, null).value())
        assertEquals(NetworkFailure.STALE_RESPONSE, late.await().failure())
        assertEquals(2, fake.connections)
    }

    @Test fun aConnectOvertakenByDisconnectDoesNotLeaveItsSocketOpen() = runBlocking {
        val fake = server()
        val device = fake.device()
        val adapter = MpdRendererAdapter(device, patient)
        val gate = CountDownLatch(1)
        fake.acceptGate = gate
        val connecting = async(Dispatchers.Default) { adapter.connect(device, null) }
        eventually { fake.connections == 1 }
        assertTrue(adapter.disconnect(device) is NetworkResult.Success)
        gate.countDown()
        assertEquals(NetworkFailure.STALE_RESPONSE, connecting.await().failure())
        eventually { 1 in fake.closedConnections }
        assertEquals(NetworkFailure.OFFLINE, adapter.observeState(device, null).failure())
    }

    @Test fun aQueueReadThatAnObservationOvertookDoesNotUndoTheObservedChange() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(patient)
        session.connect()
        session.readQueue()
        val hold = CountDownLatch(1)
        fake.holdListReply = hold
        val reading = async(Dispatchers.Default) { session.readQueue() }
        eventually { fake.requests("command_list_end").size == 2 }
        // MPD has answered the read at the old version; the change and the observation come after it.
        fake.addSong("http://nas.test/newer.flac")
        val observing = async(Dispatchers.Default) { session.observe() }
        delay(100)
        hold.countDown()
        assertEquals(0, reading.await().value().songs.size)
        observing.await().value()
        assertTrue(session.state.value.requiresQueueResync)
    }

    @Test fun aReconnectAlwaysRequiresAResyncEvenWhenTheVersionNumberIsTheSame() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.addSong("http://nas.test/a.flac")
        assertEquals(listOf("http://nas.test/a.flac"), session.readQueue().value().songs.map { it.uri })
        assertFalse(session.state.value.requiresQueueResync)
        val version = fake.version

        // MPD restarted: the queue is another song, but the playlist version is numbered the same again.
        fake.dropConnections()
        fake.restart("http://nas.test/b.flac", sameVersion = version)
        assertTrue(session.connect() is NetworkResult.Success)
        assertEquals(version, fake.version)
        assertTrue(session.state.value.requiresQueueResync)
        assertEquals(listOf("http://nas.test/b.flac"), session.readQueue().value().songs.map { it.uri })
        assertFalse(session.state.value.requiresQueueResync)
    }

    @Test fun aTimedOutReadIsReportedAsTimeoutAndNotRetriedOnItsClosedSocket() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(retrying)
        session.connect()
        val before = fake.requests("status").size
        fake.stalled += "status"
        assertEquals(NetworkFailure.TIMEOUT, session.observe().failure())
        assertEquals(before + 1, fake.requests("status").size)
    }

    @Test fun aChangeBetweenTheObservationAndTheIdleConnectionIsFoundWithoutWaitingForTheNextWindow() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(patient)
        session.connect()
        session.readQueue()
        val gate = CountDownLatch(1)
        fake.acceptGate = gate
        val watching = launch(Dispatchers.Default) { session.watch() }
        // The idle connection exists on the client side but MPD has not made it yet.
        eventually { fake.connections == 2 }
        fake.addSong("http://nas.test/in-the-gap.flac")
        gate.countDown()
        // Observing after the connection exists sees it now; waiting for the idle window would take 10 s.
        withTimeout(3_000) { while (!session.state.value.requiresQueueResync) delay(10) }
        watching.cancelAndJoin()
    }

    @Test fun losingOnlyTheIdleConnectionLosesTheServerAndTheReconnectRequiresAResync() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(patient)
        session.connect()
        session.readQueue()
        val watching = launch(Dispatchers.Default) { session.watch() }
        eventually { fake.requests("idle").isNotEmpty() }

        fake.dropConnection(fake.requests("idle").first().first)
        fake.addSong("http://nas.test/while-half-connected.flac")
        withTimeout(5_000) { watching.join() }
        assertEquals(RendererConnection.OFFLINE, session.state.value.connection)
        eventually { 1 in fake.closedConnections }

        assertTrue(session.connect() is NetworkResult.Success)
        assertTrue(session.state.value.requiresQueueResync)
    }

    @Test fun watchClosesTheIdleSocketWhenTheObservationAfterOpeningItFails() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.stalled += "status"
        withTimeout(5_000) { session.watch() }
        // The idle connection was opened (number 2) but never used for an idle request.
        assertTrue(fake.requests("idle").isEmpty())
        eventually { 2 in fake.closedConnections }
        assertEquals(RendererConnection.OFFLINE, session.state.value.connection)
    }

    @Test fun anIdleConnectionThatCannotBeOpenedInTimeLosesTheServerInsteadOfBeingRetried() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        val gate = CountDownLatch(1)
        fake.acceptGate = gate
        withTimeout(5_000) { session.watch() }
        assertEquals(2, fake.connections)
        assertEquals(RendererConnection.OFFLINE, session.state.value.connection)
        assertNull(session.state.value.observation)
        eventually { 1 in fake.closedConnections }

        gate.countDown()
        assertTrue(session.connect() is NetworkResult.Success)
        assertEquals(RendererConnection.CONNECTED, session.state.value.connection)
    }

    @Test fun aQueueReadThatFindsTheConnectionLostLeavesNoOldPlaybackStateAndCanBeReconnected() = runBlocking {
        for ((reason, lose) in listOf<Pair<NetworkFailure, (FakeMpdServer) -> Unit>>(
            NetworkFailure.OFFLINE to { it.dropConnections() },
            NetworkFailure.TIMEOUT to { it.stalled += "playlistinfo" },
        )) {
            val fake = server()
            val (_, session) = fake.session()
            session.connect()
            assertEquals(RendererPhase.STOPPED, session.state.value.observation?.phase)
            lose(fake)
            assertEquals(reason, session.readQueue().failure())
            assertEquals(RendererConnection.OFFLINE, session.state.value.connection)
            assertNull(session.state.value.observation)
            assertNull(session.state.value.capabilities)
            assertEquals(1, fake.connections)

            fake.stalled.clear()
            assertTrue(session.connect() is NetworkResult.Success)
            assertEquals(0, session.readQueue().value().songs.size)
        }
    }

    @Test fun aQueueReadOfTheReplacedConnectionDoesNotLoseTheNewOne() = runBlocking {
        val fake = server()
        val (_, session) = fake.session(patient)
        session.connect()
        fake.stalled += "playlistinfo"
        val late = async(Dispatchers.Default) { session.readQueue() }
        eventually { fake.requests("playlistinfo").isNotEmpty() }
        fake.stalled.clear()
        val gate = CountDownLatch(1)
        fake.acceptGate = gate
        val connecting = async(Dispatchers.Default) { session.connect() }
        // The old read fails while the new connection is still waiting for its greeting.
        assertTrue(late.await() is NetworkResult.Failure)
        gate.countDown()
        assertTrue(connecting.await() is NetworkResult.Success)
        assertEquals(RendererConnection.CONNECTED, session.state.value.connection)
        assertEquals(0, session.readQueue().value().songs.size)
    }

    @Test fun aTimedOutObservationLeavesNoObservation() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        assertEquals(RendererPhase.STOPPED, session.state.value.observation?.phase)
        fake.stalled += "status"
        assertEquals(NetworkFailure.TIMEOUT, session.observe().failure())
        assertNull(session.state.value.observation)
    }

    @Test fun rejectionsFromMpdBecomeFailuresNotSuccess() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.rejections["play"] = 5
        fake.rejections["stop"] = 4
        fake.rejections["setvol"] = 2
        assertEquals(NetworkFailure.UNSUPPORTED, session.sendCommand(RendererCommand.Play).failure())
        assertEquals(CommandReceipt.UNCONFIRMED, session.state.value.commandReceipt)
        assertEquals(NetworkFailure.INVALID_INPUT, session.sendCommand(RendererCommand.SetVolume(0.5)).failure())
        // A rejection is an answer: the connection stays usable.
        assertTrue(session.observe() is NetworkResult.Success)
        assertEquals(NetworkFailure.AUTH_REQUIRED, session.sendCommand(RendererCommand.Stop).failure())
        assertEquals(RendererConnection.AUTH_REQUIRED, session.state.value.connection)
    }

    @Test fun aListRejectedAfterClearIsFailedAndTheEmptiedQueueIsReportedAsAChange() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.addSong("http://nas.test/before.flac")
        session.readQueue()
        fake.rejections["addid"] = 2
        assertEquals(NetworkFailure.INVALID_INPUT, session.sendCommand(resource("http://nas.test/new.flac")).failure())
        assertEquals(0, fake.queue.size)
        assertTrue(session.observe() is NetworkResult.Success)
        assertTrue(session.state.value.requiresQueueResync)
    }

    @Test fun volumeAndSeekAreEncodedAsMpdNumbers() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        session.sendCommand(RendererCommand.SetVolume(0.375))
        session.sendCommand(RendererCommand.Seek(90_050))
        assertEquals("setvol \"38\"", fake.requests("setvol").single().second)
        assertEquals("seekcur \"90.050\"", fake.requests("seekcur").single().second)
    }

    @Test fun argumentsAreQuotedSoAUriCannotInjectAnotherCommand() = runBlocking {
        val fake = server()
        val device = fake.device()
        val adapter = MpdRendererAdapter(device, policy)
        adapter.connect(device, null)
        adapter.getCapabilities(device, null)
        val uri = "http://nas.test/a\" \"clear\\b c.flac"
        assertEquals(CommandReceipt.ACKNOWLEDGED, adapter.sendCommand(device, resource(uri), null).value())
        assertEquals(listOf(uri), fake.queue.map { it.uri })
        assertEquals(1, fake.requests("addid").size)
        assertEquals(1, fake.requests("clear").size)
    }

    @Test fun aLineBreakCannotBeEncodedSoItIsRefusedBeforeAnythingIsSent() = runBlocking {
        for (bad in listOf("http://nas.test/a\nclear", "a\rb", "a\u0000b", "\uD800", "x".repeat(9000))) {
            assertEquals(NetworkFailure.INVALID_INPUT, assertThrows(MpdFailure::class.java) { mpdCommand("addid", bad) }.reason)
        }
        val fake = server()
        val device = fake.device()
        val adapter = MpdRendererAdapter(device, policy)
        adapter.connect(device, null)
        adapter.getCapabilities(device, null)
        val sent = fake.log.size
        assertEquals(NetworkFailure.INVALID_INPUT, adapter.sendCommand(device, resource("http://nas.test/a\nclear"), null).failure())
        assertEquals(sent, fake.log.size)

        val (_, session) = fake.session()
        session.connect()
        val sentByClient = fake.log.size
        assertEquals(NetworkFailure.INVALID_INPUT, session.sendCommand(resource("http://nas.test/a\nclear")).failure())
        assertEquals(sentByClient, fake.log.size)
    }

    @Test fun onlyTheConfiguredServerIsEverContacted() = runBlocking {
        val fake = server()
        val other = server()
        val adapter = MpdRendererAdapter(fake.device(), policy)
        assertEquals(NetworkFailure.INVALID_INPUT, adapter.connect(other.device(), null).failure())
        assertEquals(NetworkFailure.INVALID_INPUT, adapter.connect(fake.device("other-room"), null).failure())
        assertEquals(0, fake.connections + other.connections)
        assertEquals(listOf("mpd-room"), adapter.discover(10).value().map { it.id })
        assertEquals(NetworkFailure.OFFLINE, adapter.observeState(fake.device(), null).failure())
    }

    @Test fun anOversizedReplyIsRejectedAndTheConnectionClosed() = runBlocking {
        val fake = server()
        val (_, session) = fake.session()
        session.connect()
        fake.oversizedStatus = true
        assertEquals(NetworkFailure.INVALID_RESPONSE, session.observe().failure())
        eventually { 1 in fake.closedConnections }
    }

    @Test fun aPasswordIsEncodedAndAWrongOneIsAuthRequired() = runBlocking {
        val fake = server { password = "pa\"ss\\word" }
        val device = fake.device()
        val adapter = MpdRendererAdapter(device, policy)
        assertEquals(NetworkFailure.AUTH_REQUIRED, adapter.connect(device, "wrong".toByteArray()).failure())
        eventually { 1 in fake.closedConnections }
        val secret = "pa\"ss\\word".toByteArray()
        assertEquals("mpd-room", adapter.connect(device, secret).value())
        assertTrue(adapter.getCapabilities(device, null) is NetworkResult.Success)
        assertEquals(NetworkFailure.INVALID_INPUT, adapter.connect(device, "line\nbreak".toByteArray()).failure())
    }

    @Test fun cancellingAConnectingCallClosesItsSocket() = runBlocking {
        val fake = FakeMpdServer(greeting = "").also { servers += it }
        val (_, session) = fake.session(patient)
        val connecting = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { session.connect() }
        eventually { fake.connections == 1 }
        connecting.cancelAndJoin()
        eventually { 1 in fake.closedConnections }
    }
}

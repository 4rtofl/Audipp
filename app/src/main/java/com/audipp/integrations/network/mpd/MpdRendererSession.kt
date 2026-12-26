package com.audipp.integrations.network.mpd

import com.audipp.integrations.network.CommandReceipt
import com.audipp.integrations.network.NetworkAccess
import com.audipp.integrations.network.NetworkCalls
import com.audipp.integrations.network.NetworkCredential
import com.audipp.integrations.network.NetworkCredentials
import com.audipp.integrations.network.NetworkFailure
import com.audipp.integrations.network.NetworkRendererClient
import com.audipp.integrations.network.NetworkResult
import com.audipp.integrations.network.RendererCommand
import com.audipp.integrations.network.RendererConnection
import com.audipp.integrations.network.RendererDevice
import com.audipp.integrations.network.RendererObservation
import com.audipp.playback.source.ResolutionContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One owner's connection to one MPD server. [watch] keeps the observation current while the owner needs it;
 * a lost connection ends it, and only an explicit [connect] by the owner brings it back.
 * `requiresQueueResync` in [state] mirrors whether the MPD queue differs from what Audipp last read or wrote.
 */
internal class MpdRendererSession(
    private val adapter: MpdRendererAdapter,
    private val device: RendererDevice,
    private val context: ResolutionContext,
    private val currentContext: () -> ResolutionContext,
    calls: NetworkCalls = NetworkCalls(),
    credentials: NetworkCredentials? = null,
    credential: NetworkCredential? = null,
) {
    // A failed or timed-out request closes its connection, so a retry would only find it closed and replace
    // the real reason with OFFLINE. The owner retries by connecting again.
    private val singleAttempt = NetworkCalls(calls.policy.copy(maxAttempts = 1))
    private val client = NetworkRendererClient(adapter, device, context, currentContext, singleAttempt, credentials, credential)
    private val access = NetworkAccess(device.endpoint, singleAttempt, credentials, credential)
    private val observing = Mutex()
    val state = client.state

    suspend fun connect(): NetworkResult<Unit> {
        val connected = client.connect()
        if (connected is NetworkResult.Failure) return connected
        return when (val capabilities = client.getCapabilities()) {
            is NetworkResult.Failure -> capabilities
            is NetworkResult.Success -> when (val observed = if (capabilities.value.canObserveState) observe() else null) {
                is NetworkResult.Failure -> observed
                else -> NetworkResult.Success(Unit)
            }
        }
    }

    suspend fun observe(): NetworkResult<RendererObservation> = observing.withLock {
        client.observeState().also {
            if (it is NetworkResult.Success) client.setQueueResync(adapter.resyncRequired)
        }
    }

    // The receipt only says MPD accepted the command; the observation after it says what MPD is doing.
    suspend fun sendCommand(command: RendererCommand): NetworkResult<CommandReceipt> {
        val receipt = client.sendCommand(command)
        if (receipt is NetworkResult.Success && state.value.capabilities?.canObserveState == true) observe()
        return receipt
    }

    suspend fun readQueue(): NetworkResult<MpdQueue> {
        val generation = client.connectedGeneration()
        val result = access.call(rejection = ::rejection) { adapter.readQueue(device) }
        when (result) {
            is NetworkResult.Success -> client.setQueueResync(adapter.resyncRequired)
            is NetworkResult.Failure -> if (generation != null && result.reason in lost) lose(generation)
        }
        return result
    }

    /**
     * Returns when the connection is lost, the output changes, or MPD cannot report changes. Whichever way it
     * returns, the idle connection is closed. Losing either of the two connections loses the server: without
     * the idle connection changes can no longer be followed, and a request that failed has closed the control one.
     */
    suspend fun watch() {
        val generation = client.connectedGeneration() ?: return
        try {
            while (rejection() == null) {
                val idle = access.call(retrySafe = false, rejection = ::rejection) { adapter.openIdle(device, it) }
                if (idle is NetworkResult.Failure) {
                    if (idle.reason in lost) lose(generation)
                    return
                }
                val observed = observe()
                if (observed is NetworkResult.Failure) {
                    if (observed.reason in lost) lose(generation)
                    return
                }
                val change = access.call(retrySafe = false, rejection = ::rejection) { adapter.awaitChange(device) }
                // Only this TIMEOUT means "nothing changed"; anywhere else the server did not answer.
                if (change is NetworkResult.Failure && change.reason != NetworkFailure.TIMEOUT) {
                    if (change.reason in lost) lose(generation)
                    return
                }
            }
        } finally {
            adapter.closeIdle(device)
        }
    }

    // Closes what is left of that connection and publishes OFFLINE; the owner reconnects explicitly.
    private fun lose(generation: Long) = client.loseConnection(generation, adapter::closeLinks)

    suspend fun disconnect(): NetworkResult<Unit> = client.disconnect()

    private fun rejection(): NetworkFailure? = when {
        currentContext() != context -> NetworkFailure.STALE_RESPONSE
        state.value.connection != RendererConnection.CONNECTED -> NetworkFailure.OFFLINE
        else -> null
    }

    private companion object {
        val lost = setOf(NetworkFailure.OFFLINE, NetworkFailure.TIMEOUT, NetworkFailure.IO, NetworkFailure.INVALID_RESPONSE)
    }
}

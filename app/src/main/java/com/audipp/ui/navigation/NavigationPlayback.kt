package com.audipp.ui.navigation

import android.content.Context
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionResult
import com.audipp.R
import com.audipp.audio.route.OutputConfirmation
import com.audipp.domain.model.AudioFormat
import com.audipp.domain.model.Availability
import com.audipp.domain.model.ErrorDomain
import com.audipp.domain.model.PlaybackPhase
import com.audipp.domain.model.PlaybackSnapshot
import com.audipp.domain.model.QueueEntryId
import com.audipp.domain.model.SourceRef
import com.audipp.domain.model.TransitionId
import com.audipp.domain.model.VariantId
import com.audipp.playback.OutputConfirmationRequest
import com.audipp.playback.PlaybackConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor

internal sealed interface NavigationPlaybackState {
    val queueId: String? get() = null

    data object Connecting : NavigationPlaybackState
    data object Disconnected : NavigationPlaybackState
    data object Idle : NavigationPlaybackState
    data class QueueIdle(override val queueId: String) : NavigationPlaybackState
    data class Failed(
        val domain: ErrorDomain,
        val entryId: QueueEntryId? = null,
        override val queueId: String? = null,
    ) : NavigationPlaybackState
    data class Current(
        val phase: PlaybackPhase,
        val title: String?,
        val artist: String?,
        val control: PlaybackControl?,
        val outputConfirmation: OutputConfirmationRequest? = null,
        val variantId: VariantId? = null,
        val source: SourceRef? = null,
        /** The library's declared format of the source, not the decoder or output format. */
        val sourceFormat: AudioFormat? = null,
        val positionMs: Long? = null,
        val durationMs: Long? = null,
        val seekCommandAvailable: Boolean = false,
        val observedOutput: ObservedOutput = ObservedOutput.Unobserved,
        val entryId: QueueEntryId? = null,
        override val queueId: String? = null,
        val canSkipPrevious: Boolean = false,
        val canSkipNext: Boolean = false,
    ) : NavigationPlaybackState {
        val seek: SeekState
            get() = when {
                outputConfirmation != null -> SeekState.Blocked(SeekBlock.OUTPUT_CONFIRMATION, positionMs, durationMs)
                phase != PlaybackPhase.PLAYING && phase != PlaybackPhase.PAUSED ->
                    SeekState.Blocked(SeekBlock.PREPARING, positionMs, durationMs)
                durationMs == null -> SeekState.Blocked(SeekBlock.UNKNOWN_DURATION, positionMs, null)
                !seekCommandAvailable -> SeekState.Blocked(SeekBlock.NOT_SEEKABLE, positionMs, durationMs)
                else -> SeekState.Available(positionMs, durationMs)
            }

        @get:StringRes
        val statusLabel: Int
            get() = when {
                outputConfirmation != null -> R.string.now_playing_status_silent
                phase == PlaybackPhase.RESOLVING || phase == PlaybackPhase.BUFFERING ||
                    phase == PlaybackPhase.ADVANCING -> R.string.playback_loading
                phase == PlaybackPhase.PLAYING -> R.string.playback_playing
                else -> R.string.playback_paused
            }
    }
}

internal sealed interface PlayRequest {
    data object Accepted : PlayRequest
    data object Missing : PlayRequest
    data object Disconnected : PlayRequest
    data class Rejected(val domain: ErrorDomain) : PlayRequest
}

/**
 * Waits for the service's answer on [executor]. A cancelled wait cancels the future, whose listener then ignores it;
 * a failed request becomes Disconnected. Neither may throw on the executor's thread.
 */
internal suspend fun ListenableFuture<SessionResult>.awaitPlayRequest(executor: Executor): PlayRequest =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel(false) }
        addListener({
            if (isCancelled) return@addListener
            val request = try {
                val result = get()
                if (result.resultCode == SessionResult.RESULT_SUCCESS) PlayRequest.Accepted
                else PlayRequest.Rejected(PlaybackConnection.error(result)?.domain ?: ErrorDomain.UNKNOWN)
            } catch (_: ExecutionException) {
                PlayRequest.Disconnected
            }
            continuation.resume(request)
        }, executor)
    }

internal enum class SeekBlock { OUTPUT_CONFIRMATION, PREPARING, UNKNOWN_DURATION, NOT_SEEKABLE }

internal sealed interface SeekState {
    data class Blocked(val reason: SeekBlock, val positionMs: Long?, val durationMs: Long?) : SeekState
    data class Available(val positionMs: Long?, val durationMs: Long) : SeekState
}

/** `AudioDeviceInfo` types the AudioTrack is routed to right now; a paused or unreadable route is Unobserved. */
internal sealed interface ObservedOutput {
    data object Unobserved : ObservedOutput
    data class Single(val androidType: Int) : ObservedOutput
    data object Multiple : ObservedOutput
}

internal fun List<Int>?.toObservedOutput() = when (this?.size) {
    null, 0 -> ObservedOutput.Unobserved
    1 -> ObservedOutput.Single(first())
    else -> ObservedOutput.Multiple
}

internal data class PlaybackControl(
    val entryId: QueueEntryId,
    val transitionId: TransitionId?,
    val pause: Boolean,
)

internal fun PlaybackSnapshot.controlFor(
    mediaId: String?,
    playPauseAvailable: Boolean,
    preparedTransition: TransitionId? = null,
): PlaybackControl? {
    val entry = currentEntryId ?: return null
    if (phase == PlaybackPhase.IDLE && queue != null && mediaId == null && playPauseAvailable) {
        return PlaybackControl(entry, transitionId = null, pause = false)
    }
    // An output revision invalidates the plan without dropping the service's prepared media item.
    val transition = executionPlan?.transitionId ?: preparedTransition ?: return null
    if (entry.value != mediaId || !playPauseAvailable || effectiveSource?.availability != Availability.PLAYABLE) {
        return null
    }
    return when {
        phase == PlaybackPhase.PLAYING && executionPlan?.capabilities?.canPause != false ->
            PlaybackControl(entry, transition, pause = true)
        phase == PlaybackPhase.PAUSED && executionPlan?.capabilities?.canPlay != false ->
            PlaybackControl(entry, transition, pause = false)
        else -> null
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class NavigationPlayback(private val context: Context) {
    private var controller: MediaController? = null

    // MediaController callbacks and commands run on the same looper as viewModelScope.
    fun observe() = callbackFlow<NavigationPlaybackState> {
        trySend(NavigationPlaybackState.Connecting)
        fun publish(current: MediaController) {
            if (current === controller) trySend(current.presentation())
        }

        val playerListener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_AVAILABLE_COMMANDS_CHANGED)) {
                    publish(player as MediaController)
                }
            }
        }
        val listener = object : MediaController.Listener {
            override fun onExtrasChanged(current: MediaController, extras: Bundle) {
                publish(current)
            }

            override fun onDisconnected(current: MediaController) {
                trySend(NavigationPlaybackState.Disconnected)
                close()
            }
        }
        val future = PlaybackConnection.connect(context, listener)
        future.addListener({
            if (!isActive) return@addListener
            val current = try {
                future.get()
            } catch (_: ExecutionException) {
                null
            } catch (_: java.util.concurrent.CancellationException) {
                null
            }
            if (current == null || !current.isConnected) {
                trySend(NavigationPlaybackState.Disconnected)
                close()
            } else {
                controller = current
                current.addListener(playerListener)
                publish(current)
            }
        }, ContextCompat.getMainExecutor(context))
        awaitClose {
            controller?.removeListener(playerListener)
            controller = null
            MediaController.releaseFuture(future)
        }
    }.catch {
        if (it is CancellationException || it !is Exception) throw it
        emit(NavigationPlaybackState.Disconnected)
    }

    fun toggle(requested: PlaybackControl) {
        val current = controller?.takeIf { it.isConnected } ?: return
        if (PlaybackConnection.outputConfirmation(current.sessionExtras) != null) return
        if (current.control(current.snapshot()) != requested) return
        if (requested.pause) current.pause() else current.play()
    }

    suspend fun playQueue(queueId: String, entryId: QueueEntryId, revision: Long): PlayRequest {
        val current = controller?.takeIf { it.isConnected } ?: return PlayRequest.Disconnected
        return PlaybackConnection.playQueue(current, queueId, entryId, revision)
            .awaitPlayRequest(ContextCompat.getMainExecutor(context))
    }

    fun seek(positionMs: Long) {
        val current = controller?.takeIf { it.isConnected } ?: return
        if (PlaybackConnection.outputConfirmation(current.sessionExtras) != null) return
        if (current.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) current.seekTo(positionMs)
    }

    fun skipTrack(previous: Boolean) {
        val current = controller?.takeIf { it.isConnected } ?: return
        if (previous) {
            if (current.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS)) current.seekToPrevious()
        } else if (current.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT)) {
            current.seekToNext()
        }
    }

    fun confirmOutput(requested: OutputConfirmationRequest) {
        val current = controller?.takeIf { it.isConnected } ?: return
        if (PlaybackConnection.outputConfirmation(current.sessionExtras) != requested) return
        if (requested.reason == OutputConfirmation.ROUTE_UNKNOWN) {
            PlaybackConnection.retryOutputObservation(current, requested.id)
        } else {
            PlaybackConnection.confirmOutput(current, requested.id)
        }
    }

    private fun MediaController.presentation(): NavigationPlaybackState {
        val snapshot = snapshot() ?: return NavigationPlaybackState.Disconnected
        if (snapshot.phase == PlaybackPhase.ERROR) {
            return NavigationPlaybackState.Failed(
                snapshot.error?.domain ?: ErrorDomain.UNKNOWN, snapshot.currentEntryId, snapshot.queue?.queueId,
            )
        }
        val queueId = snapshot.queue?.queueId
        if (snapshot.currentEntryId == null) {
            return queueId?.let { NavigationPlaybackState.QueueIdle(it) } ?: NavigationPlaybackState.Idle
        }
        val restored = snapshot.phase == PlaybackPhase.IDLE
        val metadata = if (mediaId() == snapshot.currentEntryId.value && isCommandAvailable(Player.COMMAND_GET_METADATA)) {
            mediaMetadata
        } else {
            null
        }
        val outputConfirmation = PlaybackConnection.outputConfirmation(sessionExtras)
        return NavigationPlaybackState.Current(
            phase = snapshot.phase,
            title = if (restored) sessionExtras.getString(PlaybackConnection.RESTORED_TITLE)
                else metadata?.title?.toString()?.takeIf { it.isNotBlank() },
            artist = if (restored) sessionExtras.getString(PlaybackConnection.RESTORED_ARTIST)
                else metadata?.artist?.toString()?.takeIf { it.isNotBlank() },
            control = if (outputConfirmation == null) control(snapshot) else null,
            outputConfirmation = outputConfirmation,
            variantId = PlaybackConnection.preparedVariant(sessionExtras),
            source = snapshot.effectiveSource,
            sourceFormat = PlaybackConnection.sourceFormat(sessionExtras),
            positionMs = snapshot.positionMs,
            durationMs = snapshot.durationMs,
            seekCommandAvailable = isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM),
            observedOutput = PlaybackConnection.observedOutputTypes(sessionExtras).toObservedOutput(),
            entryId = snapshot.currentEntryId,
            queueId = queueId,
            canSkipPrevious = isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS),
            canSkipNext = isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT),
        )
    }

    private fun MediaController.mediaId(): String? =
        if (isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)) currentMediaItem?.mediaId else null

    private fun MediaController.control(snapshot: PlaybackSnapshot?): PlaybackControl? =
        snapshot?.controlFor(mediaId(), isCommandAvailable(Player.COMMAND_PLAY_PAUSE),
            PlaybackConnection.preparedTransition(sessionExtras))

    private fun MediaController.snapshot(): PlaybackSnapshot? = try {
        PlaybackConnection.snapshot(sessionExtras)
    } catch (_: IllegalArgumentException) {
        null
    }
}

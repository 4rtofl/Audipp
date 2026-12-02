package com.audipp.playback

import com.audipp.audio.pcm.NativePcmProcessor
import com.audipp.audio.pcm.PcmFormat
import com.audipp.audio.pcm.PcmOpenResult
import com.audipp.audio.pcm.PcmTransform
import com.audipp.data.db.QueueRepeatMode
import com.audipp.domain.model.Availability
import com.audipp.domain.model.ErrorDomain
import com.audipp.domain.model.PlaybackCapabilities
import com.audipp.domain.model.PlaybackError
import com.audipp.domain.model.PlaybackPhase
import com.audipp.domain.model.PlaybackQueueRef
import com.audipp.domain.model.PlaybackSnapshot
import com.audipp.domain.model.QueueEntry
import com.audipp.domain.model.QueueEntryId
import com.audipp.domain.model.SourceKind
import com.audipp.domain.model.TrackVariant
import com.audipp.domain.model.TransitionId
import com.audipp.domain.model.UserAction
import com.audipp.playback.source.AdapterKey
import com.audipp.playback.source.LocalDocumentSourceAdapter
import com.audipp.playback.source.PlaybackTarget
import com.audipp.playback.source.ResolutionContext
import com.audipp.playback.source.ResolutionFailure
import com.audipp.playback.source.ResolutionRequest
import com.audipp.playback.source.SourceDescriptor
import com.audipp.playback.source.SourceResolution
import com.audipp.playback.source.SourceResolver
import com.audipp.playback.source.TargetKind
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal interface LocalPlaybackEngine {
    fun prepare(entryId: QueueEntryId, transitionId: TransitionId, document: SourceDescriptor.LocalDocument,
        startPositionMs: Long?)
    fun reset()
}

internal enum class LocalEnginePhase { BUFFERING, READY, ENDED }

// The service's application looper serializes commands and engine events, including Stop during IO.
internal class LocalPlayback(
    private val engine: LocalPlaybackEngine,
    access: suspend (String) -> Availability,
    timeoutMs: Long = 10_000,
    private val history: PlaybackHistoryRecorder? = null,
) {
    private var context = ResolutionContext(
        PlaybackTarget("android-standard", TargetKind.DEVICE), 0, newTransition(),
    )
    private val mutableSnapshot = MutableStateFlow(PlaybackSnapshot(0, PlaybackPhase.IDLE))
    val snapshot: StateFlow<PlaybackSnapshot> = mutableSnapshot.asStateFlow()
    private val mutableSchedule = MutableStateFlow<PlaybackSchedule>(PlaybackSchedule.Unknown)
    val schedule: StateFlow<PlaybackSchedule> = mutableSchedule.asStateFlow()
    private var selectedVariant: TrackVariant? = null
    internal val variant: TrackVariant? get() = selectedVariant
    private var seekPending = false
    private var pcmProcessor: NativePcmProcessor? = null
    private var pcmSetup: Any? = null
    // Kept across stop so a stopped or restored queue can still be reconciled and resumed.
    internal var queue: PlaybackQueueRef? = null
        private set
    internal val resolutionContext: ResolutionContext get() = context
    internal val resolver = SourceResolver(
        mapOf(AdapterKey(SourceKind.LOCAL, TargetKind.DEVICE) to LocalDocumentSourceAdapter(
            PlaybackCapabilities(canPlay = true, canPause = true, canReadPosition = true), access,
        )), { context }, timeoutMs = timeoutMs,
    )

    suspend fun start(
        entryId: QueueEntryId,
        variant: TrackVariant,
        queue: PlaybackQueueRef? = null,
        startPositionMs: Long? = null,
    ): PlaybackError? {
        stop()
        this.queue = queue
        val transitionId = context.transitionId
        publish(PlaybackSnapshot(0, PlaybackPhase.RESOLVING, currentEntryId = entryId))
        try {
            repeat(2) {
                val attempt = context
                val result = resolver.resolve(ResolutionRequest(variant, attempt))
                val rejection = when (result) {
                    is SourceResolution.Unavailable -> result.reason
                    is SourceResolution.Resolved -> resolver.rejectionFor(result)
                }
                currentCoroutineContext().ensureActive()
                if (context.transitionId != transitionId) throw CancellationException("Superseded playback")
                if (context.routeRevision != attempt.routeRevision) return@repeat
                rejection?.let { return fail(it.toPlaybackError()) }
                // The grant may have been revoked after resolution; the engine also opens under OS checks.
                return prepareResolved(entryId, result as SourceResolution.Resolved, startPositionMs)
            }
            return fail(playbackError(ErrorDomain.AUDIO_ROUTE, "ROUTE_CHANGED_DURING_RESOLUTION",
                true, UserAction.RETRY))
        } catch (cancelled: CancellationException) {
            if (context.transitionId == transitionId) stop()
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (context.transitionId != transitionId) throw CancellationException("Superseded playback")
            return fail(failure.toLocalPlaybackError())
        }
    }

    fun startResolvedQueueEntry(entryId: QueueEntryId, queue: PlaybackQueueRef, source: SourceResolution.Resolved) {
        if (resolver.contextFailure(source.request.context) != null) return
        stop()
        this.queue = queue
        try {
            prepareResolved(entryId, source, startPositionMs = null)
        } catch (failure: Exception) {
            fail(failure.toLocalPlaybackError(), entryId)
        }
    }

    private fun prepareResolved(
        entryId: QueueEntryId,
        source: SourceResolution.Resolved,
        startPositionMs: Long?,
    ): PlaybackError? {
        val document = source.descriptor as? SourceDescriptor.LocalDocument
            ?: return fail(ResolutionFailure.INVALID_DESCRIPTOR.toPlaybackError(), entryId)
        // A checked local document can be opened under the new attempt's tag. The OS checks its grant again.
        val plan = source.plan.copy(transitionId = context.transitionId)
        selectedVariant = source.request.variant
        publish(PlaybackSnapshot(0, PlaybackPhase.BUFFERING, currentEntryId = entryId,
            effectiveSource = plan.source, executionPlan = plan))
        engine.prepare(entryId, context.transitionId, document, startPositionMs)
        return null
    }

    fun stop() {
        history?.finish()
        invalidatePcm()
        context = context.copy(transitionId = newTransition())
        selectedVariant = null
        seekPending = false
        publish(PlaybackSnapshot(0, PlaybackPhase.IDLE))
        engine.reset()
    }

    /** Shows a restored or queue-only checkpoint without preparing the engine. */
    fun restore(queue: PlaybackQueueRef, entryId: QueueEntryId?, positionMs: Long?, error: PlaybackError?) {
        this.queue = queue
        publish(PlaybackSnapshot(0, PlaybackPhase.IDLE, currentEntryId = entryId,
            positionMs = positionMs?.takeIf { entryId != null }, error = error))
    }

    /** The queue was edited without removing the current entry. */
    fun onQueueRevision(revision: Long) {
        val current = queue ?: return
        if (revision <= current.revision) return
        queue = current.copy(revision = revision)
        publish(snapshot.value, schedule.value)
    }

    fun fail(error: PlaybackError, entryId: QueueEntryId? = snapshot.value.currentEntryId): PlaybackError {
        history?.finish()
        invalidatePcm()
        context = context.copy(transitionId = newTransition())
        selectedVariant = null
        seekPending = false
        publish(snapshot.value.copy(phase = PlaybackPhase.ERROR, currentEntryId = entryId, executionPlan = null,
            effectiveSource = null, positionMs = null, durationMs = null, error = error))
        engine.reset()
        return error
    }

    fun onSeekRequested() {
        if (snapshot.value.effectiveSource == null) return
        seekPending = true
        publish(snapshot.value.copy(positionMs = null))
    }

    fun onHistoryDiscontinuity(transitionId: TransitionId?, oldPositionMs: Long?, attemptEnded: Boolean) {
        if (!isCurrentTransition(transitionId)) return
        history?.discontinuity(oldPositionMs)
        if (attemptEnded) history?.finish()
    }

    fun onRouteRevisionChanged(revision: Long) {
        if (revision <= context.routeRevision) return
        invalidatePcm()
        context = context.copy(routeRevision = revision)
        val previous = snapshot.value
        if (previous.executionPlan != null) publish(previous.copy(executionPlan = null), schedule.value)
    }

    // Retiring the plan does not discard the prepared item needed for a confirmed restart.
    fun isCurrentTransition(transitionId: TransitionId?): Boolean =
        transitionId == context.transitionId && snapshot.value.effectiveSource != null

    fun onEngineState(
        transitionId: TransitionId,
        enginePhase: LocalEnginePhase,
        playRequested: Boolean,
        isPlaying: Boolean,
        positionMs: Long?,
        durationMs: Long?,
        canSeek: Boolean,
        speed: Double,
        observedAtEpochMs: Long,
        routeId: String? = null,
        clockChanged: Boolean = false,
    ) {
        if (!isCurrentTransition(transitionId)) return
        val previous = snapshot.value
        val plan = previous.executionPlan
        val phase = when (enginePhase) {
            LocalEnginePhase.BUFFERING -> if (playRequested) PlaybackPhase.BUFFERING else PlaybackPhase.PAUSED
            LocalEnginePhase.READY -> if (isPlaying) PlaybackPhase.PLAYING else PlaybackPhase.PAUSED
            LocalEnginePhase.ENDED -> {
                invalidatePcm()
                PlaybackPhase.ADVANCING
            }
        }
        val duration = durationMs?.takeIf { it >= 0 }
        val observedPosition = positionMs?.takeIf { it >= 0 }
        // ExoPlayer reports the requested position before applying the seek, with a masked BUFFERING state.
        if (enginePhase != LocalEnginePhase.BUFFERING && observedPosition != null) seekPending = false
        val position = observedPosition.takeUnless { seekPending }?.let {
            if (duration == null) it else it.coerceAtMost(duration)
        }
        val observed = previous.copy(phase = phase, positionMs = position, durationMs = duration,
            executionPlan = plan?.copy(capabilities = plan.capabilities.copy(canSeek = canSeek && duration != null)))
        val variant = selectedVariant
        val entryId = observed.currentEntryId
        if (variant != null && entryId != null) {
            history?.observe(entryId, variant, phase == PlaybackPhase.PLAYING, position, duration,
                speed, observedAtEpochMs, HistoryOutput(context.routeRevision, routeId),
                clockChanged = clockChanged)
        }
        if (enginePhase == LocalEnginePhase.ENDED) history?.finish(observedAtEpochMs)
        val schedule = if (variant != null && entryId != null && phase != PlaybackPhase.ADVANCING) {
            calculatePlaybackSchedule(
                observed,
                listOf(QueueEntry(entryId, variant.variantId)),
                mapOf(variant.variantId to variant.copy(durationMs = duration ?: variant.durationMs)),
                speed,
                QueueRepeatMode.OFF,
                observedAtEpochMs,
            )
        } else {
            PlaybackSchedule.Unknown
        }
        publish(observed, schedule)
    }

    suspend fun openPcmProcessor(
        transitionId: TransitionId,
        routeRevision: Long,
        format: PcmFormat,
        transform: PcmTransform,
        bufferMs: Int = 80,
    ): PcmOpenResult {
        if (transitionId != context.transitionId || routeRevision != context.routeRevision) {
            return PcmOpenResult.Rejected.STALE_PLAYBACK
        }
        val current = snapshot.value
        if (current.executionPlan == null || current.phase == PlaybackPhase.ADVANCING) {
            return PcmOpenResult.Rejected.NO_LOCAL_PLAYBACK
        }
        // The local-only resolver authorizes the document. The caller must decode that same
        // document under its OS grant; a standard Media3 plan does not attest to PCM capture.
        val attempt = Any()
        pcmSetup = attempt
        try {
            val result = withContext(Dispatchers.IO) {
                NativePcmProcessor.open(format, transform, bufferMs)
            }
            if (pcmSetup !== attempt) {
                if (result is PcmOpenResult.Ready) result.processor.close()
                return PcmOpenResult.Rejected.STALE_PLAYBACK
            }
            if (result is PcmOpenResult.Ready) {
                pcmProcessor?.close()
                pcmProcessor = result.processor
            }
            return result
        } finally {
            if (pcmSetup === attempt) pcmSetup = null
        }
    }

    fun invalidatePcm() {
        pcmSetup = null
        pcmProcessor?.close()
        pcmProcessor = null
    }

    private fun publish(value: PlaybackSnapshot, schedule: PlaybackSchedule = PlaybackSchedule.Unknown) {
        val previous = snapshot.value
        val value = value.copy(queue = queue)
        if (value.copy(revision = previous.revision) != previous || schedule != mutableSchedule.value) {
            mutableSchedule.value = schedule
            mutableSnapshot.value = value.copy(revision = previous.revision + 1)
        }
    }
}

private fun Exception.toLocalPlaybackError() = when (this) {
    is SecurityException -> ResolutionFailure.PERMISSION_REQUIRED.toPlaybackError()
    is IOException -> ResolutionFailure.SOURCE_IO.toPlaybackError()
    else -> playbackError(ErrorDomain.PLAYBACK_ENGINE, "LOCAL_ENGINE_FAILURE", true, UserAction.RETRY)
}

internal fun playbackError(domain: ErrorDomain, code: String, retryable: Boolean,
    action: UserAction? = null) = PlaybackError(domain, code, retryable, action, UUID.randomUUID().toString())

private fun newTransition() = TransitionId(UUID.randomUUID().toString())

internal fun ResolutionFailure.toPlaybackError(): PlaybackError = when (this) {
    ResolutionFailure.PERMISSION_REQUIRED -> playbackError(ErrorDomain.PERMISSION_DENIED,
        name, true, UserAction.REQUEST_PERMISSION)
    ResolutionFailure.PLAYBACK_UNSUPPORTED, ResolutionFailure.INVALID_DESCRIPTOR,
    ResolutionFailure.ADAPTER_UNAVAILABLE -> playbackError(ErrorDomain.FORMAT_UNSUPPORTED,
        name, false, UserAction.RESELECT_SOURCE)
    ResolutionFailure.SOURCE_IO, ResolutionFailure.SOURCE_MISSING,
    ResolutionFailure.SOURCE_UNAVAILABLE, ResolutionFailure.TIMEOUT, ResolutionFailure.REFRESH_REQUIRED ->
        playbackError(ErrorDomain.SOURCE_IO, name, true, UserAction.RESELECT_SOURCE)
    ResolutionFailure.RATE_LIMITED -> playbackError(ErrorDomain.SOURCE_IO, name, true, UserAction.RETRY)
    else -> playbackError(ErrorDomain.PLAYBACK_ENGINE, name, false)
}

// Keep document URIs out of IPC even when extras are addressed only to app controllers.
internal fun PlaybackSnapshot.withoutDocumentUri(): PlaybackSnapshot {
    val source = effectiveSource?.copy(localDocumentUri = null)
    return copy(effectiveSource = source, executionPlan = executionPlan?.copy(source = source!!))
}

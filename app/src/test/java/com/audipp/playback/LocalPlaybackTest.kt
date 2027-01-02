package com.audipp.playback

import android.media.AudioFormat
import com.audipp.audio.pcm.NativePcmProcessor
import com.audipp.audio.pcm.PcmFormat
import com.audipp.audio.pcm.PcmOpenResult
import com.audipp.audio.pcm.PcmSample
import com.audipp.audio.pcm.PcmTransform
import com.audipp.data.db.LibraryItem
import com.audipp.domain.model.*
import com.audipp.playback.source.SourceDescriptor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPlaybackTest {
    private val variant = TrackVariant(VariantId("five-minute"), TrackId("song"),
        SourceRef(SourceId("local:song"), SourceKind.LOCAL,
            localDocumentUri = "content://fixture/private-song", availability = Availability.PLAYABLE))
    private val entry = QueueEntryId("entry-1")

    private class Engine : LocalPlaybackEngine {
        val prepared = mutableListOf<QueueEntryId>()
        private val transitions = mutableListOf<TransitionId>()
        val transition get() = transitions.last()
        var active = false
        var failure: RuntimeException? = null
        override fun prepare(entryId: QueueEntryId, transitionId: TransitionId,
            document: SourceDescriptor.LocalDocument, startPositionMs: Long?, waveItem: LibraryItem?) {
            failure?.let { throw it }
            active = true
            prepared += entryId
            transitions += transitionId
        }
        override fun reset() { active = false }
    }

    @Test
    fun exactVariantAndEntryAreKeptAndCapabilitiesWaitForEngineObservation() = runBlocking {
        val engine = Engine()
        val checked = mutableListOf<String>()
        val playback = LocalPlayback(engine, { checked += it; Availability.PLAYABLE })
        assertNull(playback.start(entry, variant))
        val state = playback.snapshot.value
        assertEquals(listOf(variant.source.localDocumentUri), checked)
        assertEquals(PlaybackPhase.BUFFERING, state.phase)
        assertEquals(entry, state.currentEntryId)
        assertEquals(variant.variantId, state.executionPlan!!.variantId)
        assertEquals(ExecutionMode.LOCAL_DIRECT, state.executionPlan.mode)
        assertNull(state.durationMs)
        assertFalse(state.executionPlan.capabilities.canSeek)
        assertFalse(state.executionPlan.capabilities.canAccessPcm)
        playback.onEngineState(engine.transition, LocalEnginePhase.READY, true, true, 150, 100, true, 1.0, 0)
        assertEquals(100L, playback.snapshot.value.positionMs)
        assertTrue(playback.snapshot.value.executionPlan!!.capabilities.canSeek)
        playback.onEngineState(engine.transition, LocalEnginePhase.READY, false, false, 40, null, true, 1.0, 0)
        assertNull(playback.snapshot.value.durationMs)
        assertFalse(playback.snapshot.value.executionPlan!!.capabilities.canSeek)
        assertEquals(PlaybackPhase.PAUSED, playback.snapshot.value.phase)
    }

    @Test
    fun missingNativeLibraryAndUnsupportedFormatsDoNotStopStandardPlayback() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { Availability.PLAYABLE })
        assertNull(playback.start(entry, variant))
        val plan = playback.snapshot.value.executionPlan!!
        val format = PcmFormat(PcmSample.SIGNED_32, 48_000, AudioFormat.CHANNEL_OUT_STEREO)
        suspend fun open(input: PcmFormat, bufferMs: Int = 80) = playback.openPcmProcessor(
            plan.transitionId, plan.routeRevision, input, PcmTransform.PRESERVE_INTEGER, bufferMs,
        )

        assertEquals(PcmOpenResult.Rejected.UNSUPPORTED_FORMAT, open(format.copy(sampleRateHz = 384_001)))
        assertEquals(PcmOpenResult.Rejected.UNSUPPORTED_FORMAT, open(format.copy(channelMask = 0)))
        assertEquals(PcmOpenResult.Rejected.UNSUPPORTED_FORMAT, open(format.copy(sample = PcmSample.FLOAT_32)))
        assertEquals(PcmOpenResult.Rejected.UNSUPPORTED_FORMAT, open(format, bufferMs = 50))
        assertEquals(PcmOpenResult.Rejected.NATIVE_UNAVAILABLE, open(format))
        assertTrue(engine.active)
        assertFalse(playback.snapshot.value.executionPlan!!.capabilities.canAccessPcm)
        playback.stop()
        assertEquals(PcmOpenResult.Rejected.STALE_PLAYBACK, open(format))
    }

    @Test
    fun pausedBufferingKeepsPositionAndNaturalEndAdvancesWithoutPreparingAnotherItem() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { Availability.PLAYABLE })
        playback.start(entry, variant)
        playback.onEngineState(engine.transition, LocalEnginePhase.BUFFERING, false, false, 40, 100, true, 1.0, 0)
        assertEquals(PlaybackPhase.PAUSED, playback.snapshot.value.phase)
        assertEquals(40L, playback.snapshot.value.positionMs)
        playback.onEngineState(engine.transition, LocalEnginePhase.ENDED, true, false, 100, 100, true, 1.0, 0)
        assertEquals(PlaybackPhase.ADVANCING, playback.snapshot.value.phase)
        assertEquals(listOf(entry), engine.prepared)
        val plan = playback.snapshot.value.executionPlan!!
        val format = PcmFormat(PcmSample.SIGNED_32, 48_000, AudioFormat.CHANNEL_OUT_STEREO)
        assertEquals(PcmOpenResult.Rejected.NO_LOCAL_PLAYBACK, playback.openPcmProcessor(
            plan.transitionId, plan.routeRevision, format, PcmTransform.PRESERVE_INTEGER,
        ))
    }

    @Test
    fun readyForStoppedTransitionCannotReplaceIdleOrANewAttemptForTheSameEntry() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { Availability.PLAYABLE })
        playback.start(entry, variant)
        val stopped = engine.transition
        playback.stop()
        playback.onEngineState(stopped, LocalEnginePhase.READY, true, true, 0, 100, true, 1.0, 0)
        assertEquals(PlaybackPhase.IDLE, playback.snapshot.value.phase)
        assertFalse(engine.active)
        playback.start(entry, variant)
        val newAttempt = playback.snapshot.value
        playback.onEngineState(stopped, LocalEnginePhase.READY, true, true, 0, 100, true, 1.0, 0)
        assertEquals(newAttempt, playback.snapshot.value)
    }

    @Test
    fun permissionDenialStopsPreviousAudioAndRetryRequiresFreshAccess() = runBlocking {
        val engine = Engine()
        var allowed = true
        val playback = LocalPlayback(engine, {
            if (!allowed) throw SecurityException("private URI and provider details")
            Availability.PLAYABLE
        })
        playback.start(entry, variant)
        allowed = false
        val error = playback.start(QueueEntryId("entry-2"), variant)!!
        assertEquals(ErrorDomain.PERMISSION_DENIED, error.domain)
        assertEquals(UserAction.REQUEST_PERMISSION, error.userAction)
        assertFalse(engine.active)
        assertEquals(PlaybackPhase.ERROR, playback.snapshot.value.phase)
        assertNull(playback.snapshot.value.executionPlan)
        assertFalse(ModelJson.encode(error).contains("private"))
        allowed = true
        assertNull(playback.start(entry, variant))
        assertTrue(engine.active)
        assertNull(playback.snapshot.value.error)
    }

    @Test
    fun invalidSchemesAndUnregisteredSourcesNeverReachAccessOrEngine() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { error("must not open") })
        for (uri in listOf("file:///private/song", "https://example.com/song", "content://",
            "content://user:secret@fixture/song", "content://fixture/song#fragment")) {
            val error = playback.start(entry, variant.copy(source = variant.source.copy(localDocumentUri = uri)))!!
            assertEquals(ErrorDomain.FORMAT_UNSUPPORTED, error.domain)
        }
        playback.start(entry, variant.copy(source = SourceRef(SourceId("network:song"),
            SourceKind.NETWORK, availability = Availability.PLAYABLE)))
        assertTrue(engine.prepared.isEmpty())
    }

    @Test
    fun routeRevisionInvalidatesPlanWithoutInterruptingActiveStandardPlayback() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { Availability.PLAYABLE })
        assertNull(playback.start(entry, variant))
        val oldPlan = playback.snapshot.value.executionPlan!!
        playback.onEngineState(engine.transition, LocalEnginePhase.READY, false, false, 0, 500, true, 1.0, 0)

        playback.onRouteRevisionChanged(1)
        assertEquals(PlanRejection.STALE_ROUTE, oldPlan.rejectionFor(1, oldPlan.transitionId))
        assertNull(playback.snapshot.value.executionPlan)
        assertTrue(engine.active)
        assertTrue(playback.isCurrentTransition(engine.transition))
        assertEquals(
            PlaybackSchedule.RemainingDurationOnly(RemainingPlaybackTime(500, emptyMap(), 500)),
            playback.schedule.value,
        )

        playback.onSeekRequested()
        playback.onEngineState(engine.transition, LocalEnginePhase.BUFFERING, false, false, 50, 500, true, 1.0, 0)
        assertNull(playback.snapshot.value.positionMs)
        assertEquals(PlaybackSchedule.Unknown, playback.schedule.value)

        playback.onEngineState(engine.transition, LocalEnginePhase.READY, false, false, 50, 500, true, 1.0, 0)
        assertEquals(50L, playback.snapshot.value.positionMs)
        assertNull(playback.snapshot.value.executionPlan)
        assertEquals(
            PlaybackSchedule.RemainingDurationOnly(RemainingPlaybackTime(450, emptyMap(), 450)),
            playback.schedule.value,
        )

        assertNull(playback.start(entry, variant))
        assertEquals(1L, playback.snapshot.value.executionPlan!!.routeRevision)
    }

    @Test
    @Config(instrumentedPackages = ["com.audipp.audio.pcm"], shadows = [PcmOpenerShadow::class])
    fun routeRevisionClosesOpenPcmProcessorAndDiscardsLateReplacement() = runBlocking {
        val playback = LocalPlayback(Engine(), { Availability.PLAYABLE })
        assertNull(playback.start(entry, variant))
        val plan = playback.snapshot.value.executionPlan!!
        val format = PcmFormat(PcmSample.SIGNED_32, 48_000, AudioFormat.CHANNEL_OUT_STEREO)
        suspend fun open() = playback.openPcmProcessor(
            plan.transitionId, plan.routeRevision, format, PcmTransform.PRESERVE_INTEGER,
        )
        val current = (open() as PcmOpenResult.Ready).processor
        assertTrue(current.isActive)

        val gate = PcmOpenGate()
        Shadow.extract<PcmOpenerShadow>(NativePcmProcessor.Companion).nextOpen = gate
        val pending = async { open() }
        val replacement = withTimeout(5_000) { gate.prepared.await() }
        playback.onRouteRevisionChanged(plan.routeRevision + 1)
        val closedAtRouteChange = !current.isActive
        gate.release.complete(Unit)

        assertTrue(closedAtRouteChange)
        assertEquals(PcmOpenResult.Rejected.STALE_PLAYBACK, withTimeout(5_000) { pending.await() })
        assertFalse(replacement.isActive)
    }

    @Test
    @Config(instrumentedPackages = ["com.audipp.audio.pcm"], shadows = [PcmOpenerShadow::class])
    fun routeRevisionDiscardsFirstPcmOpenWhileItIsPreparing() = runBlocking {
        val playback = LocalPlayback(Engine(), { Availability.PLAYABLE })
        assertNull(playback.start(entry, variant))
        val plan = playback.snapshot.value.executionPlan!!
        val format = PcmFormat(PcmSample.SIGNED_32, 48_000, AudioFormat.CHANNEL_OUT_STEREO)
        val gate = PcmOpenGate()
        Shadow.extract<PcmOpenerShadow>(NativePcmProcessor.Companion).nextOpen = gate
        val pending = async {
            playback.openPcmProcessor(plan.transitionId, plan.routeRevision, format, PcmTransform.PRESERVE_INTEGER)
        }

        val prepared = withTimeout(5_000) { gate.prepared.await() }
        playback.onRouteRevisionChanged(plan.routeRevision + 1)
        gate.release.complete(Unit)

        assertEquals(PcmOpenResult.Rejected.STALE_PLAYBACK, withTimeout(5_000) { pending.await() })
        assertFalse(prepared.isActive)
    }

    internal class PcmOpenGate {
        val prepared = CompletableDeferred<NativePcmProcessor>()
        val release = CompletableDeferred<Unit>()
    }

    @Implements(className = "com.audipp.audio.pcm.NativePcmProcessor\$Companion", isInAndroidSdk = false)
    internal class PcmOpenerShadow {
        var nextOpen: PcmOpenGate? = null

        @Implementation
        @Suppress("UNUSED_PARAMETER")
        protected fun open(format: PcmFormat, transform: PcmTransform, bufferMs: Int): PcmOpenResult {
            // Keep close() observable on the real processor without loading Android JNI on the host.
            val processor = ReflectionHelpers.callConstructor(
                NativePcmProcessor::class.java,
                ClassParameter.from(PcmFormat::class.java, format),
                ClassParameter.from(PcmFormat::class.java, format),
                ClassParameter.from(Int::class.javaPrimitiveType, format.sampleRateHz * bufferMs / 1_000),
                ClassParameter.from(Int::class.javaPrimitiveType, -format.sample.bytes),
            )
            val gate = nextOpen
            nextOpen = null
            if (gate != null) {
                gate.prepared.complete(processor)
                runBlocking { withTimeout(5_000) { gate.release.await() } }
            }
            return PcmOpenResult.Ready(processor)
        }
    }

    @Test
    fun routeRevisionResolvesAgainAndReturnsSuccessForTheSameRequest() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val engine = Engine()
        val playback = LocalPlayback(engine, {
            if (opened.complete(Unit)) {
                finish.await()
                Availability.MISSING
            } else {
                Availability.PLAYABLE
            }
        })

        val pending = async { playback.start(entry, variant) }
        withTimeout(2_000) { opened.await() }
        playback.onRouteRevisionChanged(1)
        finish.complete(Unit)
        assertNull(withTimeout(2_000) { pending.await() })
        assertEquals(PlaybackPhase.BUFFERING, playback.snapshot.value.phase)
        assertTrue(engine.active)
        assertEquals(1L, playback.snapshot.value.executionPlan!!.routeRevision)
        assertEquals(entry, playback.snapshot.value.currentEntryId)
        assertEquals(listOf(entry), engine.prepared)
    }

    @Test
    fun routeRevisionChangingAgainReturnsRetryableRouteError() = runBlocking {
        val opened = List(2) { CompletableDeferred<Unit>() }
        val finish = List(2) { CompletableDeferred<Unit>() }
        val engine = Engine()
        var attempts = 0
        val playback = LocalPlayback(engine, {
            val attempt = attempts++
            opened[attempt].complete(Unit)
            finish[attempt].await()
            Availability.PLAYABLE
        })

        val pending = async { playback.start(entry, variant) }
        for (attempt in opened.indices) {
            withTimeout(2_000) { opened[attempt].await() }
            playback.onRouteRevisionChanged(attempt + 1L)
            finish[attempt].complete(Unit)
        }

        val error = requireNotNull(withTimeout(2_000) { pending.await() })
        assertEquals(ErrorDomain.AUDIO_ROUTE, error.domain)
        assertEquals("ROUTE_CHANGED_DURING_RESOLUTION", error.code)
        assertTrue(error.retryable)
        assertEquals(UserAction.RETRY, error.userAction)
        assertEquals(PlaybackPhase.ERROR, playback.snapshot.value.phase)
        assertEquals(error, playback.snapshot.value.error)
        assertTrue(engine.prepared.isEmpty())
    }

    @Test
    fun missingAndIoFailuresAreCommonErrorsAndNeverPrepare() = runBlocking {
        for (access in listOf<suspend (String) -> Availability>(
            { Availability.MISSING }, { throw IOException("content://private") })) {
            val engine = Engine()
            val playback = LocalPlayback(engine, access)
            assertEquals(ErrorDomain.SOURCE_IO, playback.start(entry, variant)!!.domain)
            assertFalse(engine.active)
            assertTrue(engine.prepared.isEmpty())
        }
    }

    @Test
    fun stopDuringSlowAccessCannotRestartEvenIfProviderIgnoresCancellation() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val engine = Engine()
        val playback = LocalPlayback(engine, {
            opened.complete(Unit)
            withContext(NonCancellable) { finish.await() }
            Availability.PLAYABLE
        })
        val pending = async { playback.start(entry, variant) }
        withTimeout(2_000) { opened.await() }
        playback.stop()
        pending.cancel()
        finish.complete(Unit)
        pending.join()
        assertEquals(PlaybackPhase.IDLE, playback.snapshot.value.phase)
        assertTrue(engine.prepared.isEmpty())
        assertFalse(engine.active)
    }

    @Test
    fun supersededUncancelledResponseCannotResetNewPlayback() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val engine = Engine()
        var first = true
        val playback = LocalPlayback(engine, {
            if (first) {
                first = false
                opened.complete(Unit)
                finish.await()
            }
            Availability.PLAYABLE
        })
        val pending = async { playback.start(entry, variant) }
        withTimeout(2_000) { opened.await() }
        val next = QueueEntryId("entry-2")
        playback.start(next, variant)
        finish.complete(Unit)
        try { pending.await(); fail("old response must cancel") } catch (_: CancellationException) { }
        assertEquals(listOf(next), engine.prepared)
        assertEquals(next, playback.snapshot.value.currentEntryId)
        assertTrue(engine.active)
    }

    @Test
    fun timeoutAndCancellationLeaveNoPreparedSource() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { awaitCancellation() }, timeoutMs = 20)
        assertEquals("TIMEOUT", playback.start(entry, variant)!!.code)
        assertFalse(engine.active)
        val pending = async { playback.start(entry, variant) }
        pending.cancel()
        pending.join()
        assertTrue(engine.prepared.isEmpty())
    }

    @Test
    fun engineFailureClearsResourcesAndLateStateDoesNotHideError() = runBlocking {
        val engine = Engine()
        val playback = LocalPlayback(engine, { Availability.PLAYABLE })
        playback.start(entry, variant)
        val error = playbackError(ErrorDomain.FORMAT_UNSUPPORTED, "LOCAL_FORMAT_UNSUPPORTED", false)
        playback.fail(error)
        playback.onEngineState(engine.transition, LocalEnginePhase.READY, true, true, 0, null, true, 1.0, 0)
        assertFalse(engine.active)
        assertEquals(error, playback.snapshot.value.error)
        assertEquals(PlaybackPhase.ERROR, playback.snapshot.value.phase)
        engine.failure = SecurityException("content://private")
        assertEquals(ErrorDomain.PERMISSION_DENIED, playback.start(entry, variant)!!.domain)
        assertFalse(engine.active)
    }

    @Test
    fun sessionSnapshotNeverContainsDocumentUriOrInventedOutputEvidence() = runBlocking {
        val playback = LocalPlayback(Engine(), { Availability.PLAYABLE })
        playback.start(entry, variant)
        val snapshot = playback.snapshot.value.withoutDocumentUri()
        assertNull(snapshot.effectiveSource!!.localDocumentUri)
        assertEquals(snapshot.effectiveSource, snapshot.executionPlan!!.source)
        assertFalse(ModelJson.encode(snapshot).contains("content://"))
        assertEquals(variant.variantId, snapshot.executionPlan.variantId)
    }
}

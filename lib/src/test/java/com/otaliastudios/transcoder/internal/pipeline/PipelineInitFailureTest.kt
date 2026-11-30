package com.otaliastudios.transcoder.internal.pipeline

import com.otaliastudios.transcoder.internal.utils.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * A step that fails to initialize (a decoder whose codec can't start, error 1100) must not leave
 * the pipeline's other steps holding codecs or EGL resources: nothing else can release them.
 */
class PipelineInitFailureTest {

    private class FakeStep(
        private val failure: RuntimeException? = null,
        private val releaseFailure: RuntimeException? = null,
    ) : Step<Unit, Channel, Unit, Channel> {
        override val channel = Channel
        var releases = 0

        override fun initialize(next: Channel) {
            failure?.let { throw it }
        }

        override fun step(state: State.Ok<Unit>, fresh: Boolean): State<Unit> = State.Ok(Unit)

        override fun release() {
            releases++
            releaseFailure?.let { throw it }
        }
    }

    @Before
    fun quietLogs() {
        Logger.setLogLevel(Logger.LEVEL_ERROR)
    }

    @Test
    fun releasesEveryStepWhenAStepFailsToInitialize() {
        val startFailed = IllegalStateException("start failed")
        val reader = FakeStep()
        val decoder = FakeStep(failure = startFailed)
        val renderer = FakeStep()
        val encoder = FakeStep()
        val writer = FakeStep()

        try {
            Pipeline.build("Video") { reader + decoder + renderer + encoder + writer }
            fail("The decoder's init failure must reach the caller")
        } catch (e: IllegalStateException) {
            assertSame(startFailed, e)
        }

        for (step in listOf(reader, decoder, renderer, encoder, writer)) {
            assertEquals(1, step.releases)
        }
    }

    @Test
    fun keepsReleasingWhenOneReleaseThrows() {
        val startFailed = IllegalStateException("start failed")
        val releaseFailed = IllegalStateException("stop on a codec that never started")
        val reader = FakeStep()
        val decoder = FakeStep(failure = startFailed, releaseFailure = releaseFailed)
        val encoder = FakeStep()

        try {
            Pipeline.build("Video") { reader + decoder + encoder }
            fail("The decoder's init failure must reach the caller")
        } catch (e: IllegalStateException) {
            assertSame(startFailed, e)
            assertTrue(e.suppressed.contains(releaseFailed))
        }

        assertEquals(1, reader.releases)
        assertEquals(1, encoder.releases)
    }

    @Test
    fun doesNotReleaseStepsOfAPipelineThatInitialized() {
        val reader = FakeStep()
        val writer = FakeStep()

        Pipeline.build("Video") { reader + writer }

        assertEquals(0, reader.releases)
        assertEquals(0, writer.releases)
    }
}

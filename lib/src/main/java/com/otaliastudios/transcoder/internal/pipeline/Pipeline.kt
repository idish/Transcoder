package com.otaliastudios.transcoder.internal.pipeline

import com.otaliastudios.transcoder.internal.codec.Encoder
import com.otaliastudios.transcoder.internal.utils.Logger

internal typealias AnyStep = Step<Any, Channel, Any, Channel>

class Pipeline private constructor(name: String, private val chain: List<AnyStep>) {

    private val log = Logger("Pipeline($name)")
    private var headState: State.Ok<Any> = State.Ok(Unit)
    private var headIndex = 0

    init {
        try {
            chain.zipWithNext().reversed().forEach { (first, next) ->
                first.initialize(next = next.channel)
            }
        } catch (e: Throwable) {
            // Nothing holds a pipeline whose init threw, so nobody else can release its steps.
            // The Decoder allocates its codec when it is constructed: a codec that fails to start
            // (error 1100, ERROR_INSUFFICIENT_RESOURCE) would keep its hardware instance until the
            // GC finalizes it, and the caller's retry would find even fewer codecs free.
            releaseAfterFailedInit(e)
            throw e
        }
    }

    private fun releaseAfterFailedInit(cause: Throwable) {
        chain.forEach { step ->
            try {
                step.release()
            } catch (e: Exception) {
                log.w("release() of ${step.name} after a failed init threw: $e")
                cause.addSuppressed(e)
            }
        }
    }

    /** The encoder: fed once per pass, but it hands back one output per drain. -1 without one (thumbnails). */
    private val tailIndex = chain.indexOfLast { it is Encoder }

    // Returns Eos, Ok or Wait
    fun execute(): State<Unit> {
        val result = executeChain()
        if (result is State.Eos || headIndex != 0) return result
        return if (drainReadyTail()) State.Eos(Unit) else result
    }

    /**
     * Every pass draws one frame into the encoder but takes at most one output from it, so each pass
     * where the encoder isn't ready yet leaves an output behind for good. Once those fill the codec's
     * output buffers it stops taking input, and the next frame draw (a dequeue on the encoder's input
     * surface) blocks forever: the share export hung this way on long 1080p clips, which drop no frames
     * to catch up on. Take every output that is already ready. Only before EOS reaches the pipeline, so
     * end-of-stream handling stays as it was. Returns whether the tail reached EOS.
     */
    private fun drainReadyTail(): Boolean {
        if (tailIndex < 0) return false
        repeat(MAX_TAIL_DRAINS) {
            var state = executeStep(headState, chain[tailIndex], fresh = false) ?: return false
            if (state is State.Eos) {
                headState = state
                headIndex = tailIndex + 1
            }
            for (index in tailIndex + 1 until chain.size) {
                state = executeStep(state, chain[index], fresh = true) ?: return false
                if (state is State.Eos) {
                    headState = state
                    headIndex = index + 1
                }
            }
            if (state is State.Eos) return true
        }
        return false
    }

    private fun executeChain(): State<Unit> {
        log.v("execute(): starting. head=$headIndex steps=${chain.size} remaining=${chain.size - headIndex}")
        val head = headIndex
        var state = headState
        chain.forEachIndexed { index, step ->
            if (index < head) return@forEachIndexed
            val fresh = head == 0 || index != head
            state = executeStep(state, step, fresh) ?: run {
                log.v(
                    "execute(): step ${step.name} (#$index/${chain.size}) is waiting. " +
                        "headState=$headState headIndex=$headIndex"
                )
                return State.Wait
            }
            // log.v("execute(): executed ${step.name} (#$index/${chain.size}). result=$state")
            if (state is State.Eos) {
                log.i("execute(): EOS from ${step.name} (#$index/${chain.size}).")
                headState = state
                headIndex = index + 1
            }
        }
        return when {
            chain.isEmpty() -> State.Eos(Unit)
            state is State.Eos -> State.Eos(Unit)
            else -> State.Ok(Unit)
        }
    }

    fun release() {
        chain.forEach { it.release() }
    }

    private fun executeStep(
        previous: State.Ok<Any>,
        step: AnyStep,
        fresh: Boolean
    ): State.Ok<Any>? {
        return when (val state = step.step(previous, fresh)) {
            is State.Ok -> state
            is State.Retry -> executeStep(previous, step, fresh = false)
            is State.Wait -> null
        }
    }

    companion object {
        /** More than any codec keeps outputs in flight; only a bound against a misbehaving codec. */
        private const val MAX_TAIL_DRAINS = 64

        @Suppress("UNCHECKED_CAST")
        fun build(
            name: String,
            builder: () -> Builder<*, Channel> = { Builder<Unit, Channel>() }
        ): Pipeline {
            return Pipeline(name, builder().steps as List<AnyStep>)
        }
    }

    class Builder<D : Any, C : Channel> internal constructor(
        internal val steps: List<Step<*, *, *, *>> = listOf()
    ) {
        operator fun <NewData : Any, NewChannel : Channel> plus(
            step: Step<D, C, NewData, NewChannel>
        ): Builder<NewData, NewChannel> = Builder(steps + step)
    }
}

operator fun <CurrData : Any, CurrChannel : Channel, NewData : Any, NewChannel : Channel>
Step<Unit, Channel, CurrData, CurrChannel>.plus(other: Step<CurrData, CurrChannel, NewData, NewChannel>):
    Pipeline.Builder<NewData, NewChannel> {
    return Pipeline.Builder<CurrData, CurrChannel>(listOf(this)) + other
}

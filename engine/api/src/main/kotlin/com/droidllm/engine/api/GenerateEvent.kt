package com.droidllm.engine.api

/**
 * One event from an [InferenceEngine.generate] stream (`docs/04-engine-api.md` §1).
 *
 * A successful stream emits [Started] once, then zero or more [Token]s interleaved with throttled
 * [Progress] samples, then [Stats] (at least at finish, §4), and ends with exactly one [Finished]; a
 * failure instead ends with a single [Failed].
 */
sealed interface GenerateEvent {

    /**
     * Prefill has begun: the engine is reading the prompt, before the first [Token]
     * (`docs/08-improvement-plan.md` §2 A2). Emitted once at the top of a run so the UI can show
     * that work has started instead of looking frozen while it waits for output.
     *
     * [promptTokens] is the prompt length the engine reports as the run starts; it is `0` when the
     * session cannot yet know it, and the trailing [Stats] always carries the authoritative figure.
     */
    data class Started(val promptTokens: Int) : GenerateEvent

    /** One decoded token; [text] is its detokenized string, [tokenId] its vocabulary id. */
    data class Token(val text: String, val tokenId: Int) : GenerateEvent

    /**
     * A throughput sample taken mid-decode, throttled so at most a few arrive per second
     * (`docs/08-improvement-plan.md` §2 A2). [tokensPerSec] is the rate over the window since the
     * previous sample, so the header can show a live speed before the run ends.
     */
    data class Progress(val generatedTokens: Int, val tokensPerSec: Double) : GenerateEvent

    /** Throughput figures, emitted at least once at finish (`docs/04-engine-api.md` §4). */
    data class Stats(
        val promptTokens: Int,
        val generatedTokens: Int,
        val tokensPerSec: Double,
    ) : GenerateEvent

    /** The stream's terminal event: it stopped for [reason]. */
    data class Finished(val reason: StopReason) : GenerateEvent

    /** The stream's terminal event when generation could not continue. */
    data class Failed(val error: EngineError) : GenerateEvent
}

/** Why a generation stream ended (`docs/04-engine-api.md` §1, §4). */
enum class StopReason {

    /** The model emitted its end-of-generation token. */
    END_OF_TEXT,

    /** A configured stop string in [SamplingParams.stop] was matched. */
    STOP_SEQUENCE,

    /** The generation or context length limit was reached. */
    MAX_TOKENS,

    /** The collection scope was cancelled, or [Session.cancel] was called (§4). */
    CANCELLED,
}

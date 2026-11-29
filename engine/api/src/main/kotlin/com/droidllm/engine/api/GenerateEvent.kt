package com.droidllm.engine.api

/**
 * One event from an [InferenceEngine.generate] stream (`docs/04-engine-api.md` §1).
 *
 * A successful stream emits zero or more [Token]s, optionally [Stats] (at least at finish, §4), and
 * ends with exactly one [Finished]; a failure instead ends with a single [Failed].
 */
sealed interface GenerateEvent {

    /** One decoded token; [text] is its detokenized string, [tokenId] its vocabulary id. */
    data class Token(val text: String, val tokenId: Int) : GenerateEvent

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

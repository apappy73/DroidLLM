package com.droidllm.engine.api

import com.droidllm.core.model.EnginePlan
import kotlinx.coroutines.flow.Flow

/**
 * One interface for both engines (`docs/04-engine-api.md` §1). The router produces an [EnginePlan];
 * this layer executes it. The UI never sees `TextEngine` vs `VisionEngine` — only this contract,
 * with `:engine:impl` providing the native-backed implementations.
 *
 * Threading contract (§7): calls are serialized per [Session] on the engine's single decode thread,
 * and `load` / `unload` / `generate` are mutually exclusive per session. Implementations marshal
 * token delivery back to the caller's dispatcher.
 */
interface InferenceEngine {

    /**
     * Loads [plan]. Heavyweight — mmap + KV allocation — so it runs off the main thread, reports
     * progress and is cancellable (§7).
     *
     * @param plan a usable [EnginePlan.Text] or [EnginePlan.Vision]; an
     *   [EnginePlan.Unsupported] plan is a router refusal and must not be loaded.
     */
    suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel

    /**
     * Streams tokens for [input]. The returned [Flow] is cold: collecting it drives the decode loop
     * on the engine's dedicated thread (§4). Cancelling the collection — or calling
     * [Session.cancel] — stops the loop, which completes with [StopReason.CANCELLED].
     */
    fun generate(session: Session, input: Prompt, params: SamplingParams): Flow<GenerateEvent>

    /**
     * Frees the vision projector only, reclaiming the encoder's memory while the LM stays loaded
     * (§1, `docs/00-architecture.md` §4). A no-op for a text session.
     */
    suspend fun unloadProjector(session: Session)

    /** Frees the session's whole model, LM included. */
    suspend fun unload(session: Session)
}

/**
 * The result of [InferenceEngine.load] (`docs/04-engine-api.md` §1): the [session] that drives
 * generation, and the [plan] that was actually loaded — its warnings and effective context length
 * are what the UI displays.
 */
data class LoadedModel(val session: Session, val plan: EnginePlan)

/**
 * An opaque handle to one loaded model (`docs/04-engine-api.md` §1, §7). Exactly one per
 * [InferenceEngine.load]; every `generate` / `unload*` call for that model goes through it.
 */
interface Session {

    /**
     * True while the vision projector is resident. Always false for a text plan, and false after
     * [InferenceEngine.unloadProjector] — the chat UI reads it for its projector-status indicator
     * (`docs/06-ux-flows.md` §4).
     */
    val isProjectorLoaded: Boolean

    /**
     * Whether the loaded model's chat template honours `enable_thinking`, so the chat UI offers the
     * Thinking toggle only where it changes the prompt (`docs/08-improvement-plan.md` §5 D2). False
     * when the model has no usable template.
     */
    val supportsThinking: Boolean

    /**
     * Requests cancellation of the in-flight [InferenceEngine.generate]. The decode loop polls this
     * and finishes with [StopReason.CANCELLED]; a no-op when nothing is generating (§4).
     */
    fun cancel()
}

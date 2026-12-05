package com.droidllm.feature.chat

import com.droidllm.core.model.Capabilities
import com.droidllm.core.model.ChatTarget
import com.droidllm.core.model.RuntimeSettings
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import kotlinx.coroutines.flow.Flow

/**
 * The seam the chat ViewModel depends on instead of the router and the engines directly
 * (`docs/09-remote-providers.md` §2). It turns a selected [ChatTarget] into a ready [Session] — a
 * router-load for a local model, a config check for a remote one — and then streams the same
 * [GenerateEvent]s either way, so nothing downstream of `generate` changes.
 */
interface ChatBackend {

    /**
     * Opens [target]. For a local target this runs the router and loads the model; for a remote one
     * it validates the provider and returns a no-op session — there is nothing to load (R4).
     *
     * @param onRefusal invoked, and `null` returned, when the target cannot be opened (a router
     *   refusal, a load failure, or bad provider config). The refusal carries the copy the banner
     *   shows, so the backend keeps the UI out of the details.
     */
    suspend fun open(
        target: ChatTarget,
        params: OpenParams,
        onRefusal: (OpenRefusal) -> Unit = {},
    ): OpenResult?

    /** The identical stream the UI already consumes; no new event types. */
    fun generate(session: Session, prompt: Prompt, params: SamplingParams): Flow<GenerateEvent>

    /** Frees the session opened by [open]. */
    suspend fun close(session: Session)
}

/** The load-time knobs [ChatBackend.open] reads; a remote target ignores all of them. */
data class OpenParams(
    /** Retry past the router's memory gate (`docs/08-improvement-plan.md` §5 D4); local only. */
    val tryAnyway: Boolean = false,
    /** The user's load-time runtime knobs; local only. */
    val runtime: RuntimeSettings = RuntimeSettings(),
    /** The vision projector's image-token budget; local only. */
    val imageMaxTokens: Int? = null,
    /** Whether the device is heat- or power-limited, so decode threads are held back; local only. */
    val throttled: Boolean = false,
)

/**
 * A target that could not be opened. [canTryAnyway] is true only for the router's (uncalibrated)
 * memory refusal, which the banner offers a "Try anyway" retry for.
 */
data class OpenRefusal(val message: String, val canTryAnyway: Boolean = false)

/** The opened target: the [session] that drives generation, its [engine], and what it can do. */
data class OpenResult(
    val session: Session,
    /** The engine that runs [session]: a local Text/Vision engine, or the [com.droidllm.engine.remote.RemoteEngine]. */
    val engine: InferenceEngine,
    val capabilities: Capabilities,
    /** Router warning codes for the loaded plan; empty for remote (`docs/02-router.md` §5). */
    val warnings: List<String>,
)

/**
 * The two backends, chosen by the target (`docs/09-remote-providers.md` §2). Mirrors the old
 * `EngineSet.forPlan`: the ViewModel asks for the backend that can open the selected target.
 */
class ChatBackends(
    val local: ChatBackend,
    val remote: ChatBackend,
) {
    fun forTarget(target: ChatTarget): ChatBackend = if (target.isRemote) remote else local
}

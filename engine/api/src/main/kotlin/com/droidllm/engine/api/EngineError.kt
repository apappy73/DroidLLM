package com.droidllm.engine.api

/**
 * Why an engine operation failed (`docs/04-engine-api.md` §6).
 *
 * These are the engine layer's own vocabulary; they map to the router's actionable failure catalog
 * ([com.droidllm.core.model.RouterError], `docs/02-router.md` §5) before reaching the UI, so the
 * user always sees specific copy rather than a raw native error. The native side never throws across
 * JNI — it returns a status that surfaces here (`docs/00-architecture.md` §3).
 */
sealed interface EngineError {

    /** The plan's file(s) were not found on disk. */
    data object ModelNotFound : EngineError

    /** The LM failed to load: corrupt file or an unsupported architecture. */
    data object LoadFailedModel : EngineError

    /**
     * The projector failed to load — surfaced to the UI as `E_LOAD_FAILED_PROJECTOR` with the same
     * actionable copy as `E_PROJECTOR_TYPE_UNSUPPORTED` (`docs/02-router.md` §5).
     */
    data object LoadFailedProjector : EngineError

    /** The load's allocation exceeded available memory. */
    data object OutOfMemory : EngineError

    /** Prompt plus image tokens exceed the allocated context window. */
    data object ContextOverflow : EngineError

    /** The model uses a tensor type this build cannot decode. */
    data object UnsupportedQuantization : EngineError

    /** Any other native failure, carrying the raw [message] for logs. */
    data class Unknown(val message: String) : EngineError

    // --- Remote backend (`docs/09-remote-providers.md` §3.2) -------------------------------------
    // A remote engine cannot reuse the local vocabulary above: "not found"/"out of memory" describe
    // a device, not a network call, so the conditions a provider can hand back get their own cases.
    // Each maps to plain-language copy in `userMessage()`, never a raw status or JSON body.

    /** The provider could not be reached: DNS, TLS, or a timeout. */
    data object RemoteUnreachable : EngineError

    /** The provider rejected the credential (HTTP 401 / 403). */
    data object RemoteAuthFailed : EngineError

    /** The provider is throttling the caller (HTTP 429). */
    data object RemoteRateLimited : EngineError

    /** The provider answered with a 5xx status or a body that could not be parsed. */
    data object RemoteBadResponse : EngineError

    /** The prompt exceeds the provider's context window (HTTP 400). */
    data object RemoteContextOverflow : EngineError

    /** An image was sent to a model that cannot accept one (HTTP 400 / modality error). */
    data object RemoteUnsupportedInput : EngineError
}

/**
 * Thrown by [InferenceEngine.load] when a plan cannot be turned into a [LoadedModel] — generation
 * reports the same vocabulary through [GenerateEvent.Failed] instead (`docs/04-engine-api.md` §6).
 *
 * @property error the specific failure; the router maps it 1:1 to an actionable
 *   [com.droidllm.core.model.RouterError] before it reaches the UI.
 */
class EngineException(val error: EngineError) : Exception(error.toString())


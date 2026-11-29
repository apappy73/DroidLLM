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
}

/**
 * Thrown by [InferenceEngine.load] when a plan cannot be turned into a [LoadedModel] — generation
 * reports the same vocabulary through [GenerateEvent.Failed] instead (`docs/04-engine-api.md` §6).
 *
 * @property error the specific failure; the router maps it 1:1 to an actionable
 *   [com.droidllm.core.model.RouterError] before it reaches the UI.
 */
class EngineException(val error: EngineError) : Exception(error.toString())


package com.droidllm.engine.impl

import com.droidllm.engine.api.KvCacheType

// Result codes returned by NativeBridge.generate / generateMultimodal; mirrored from
// droidllm_jni.cpp. Anything < 0 is a failure.
internal const val RESULT_END_OF_TEXT = 0
internal const val RESULT_MAX_TOKENS = 1
internal const val RESULT_CANCELLED = 2
internal const val RESULT_ERROR = -1
internal const val RESULT_CONTEXT_OVERFLOW = -2

// Return values of NativeBridge.loadModel.
internal const val LOAD_MODEL_NOT_FOUND = -1L
internal const val LOAD_FAILED_MODEL = -2L
internal const val LOAD_OUT_OF_MEMORY = -3L

// The GGUF holds a tensor type this build cannot decode, so the file is newer than the runtime and
// no retry will help (docs/08-improvement-plan.md §5 D3).
internal const val LOAD_UNSUPPORTED_QUANTIZATION = -4L

/**
 * Whether a [NativeEngine.loadModel] return is a failure instead of a session handle.
 *
 * The handle is an opaque pointer to the native session, and on a device that tags heap pointers
 * its top bits are set, so the value is routinely negative and cannot be told apart from an error
 * code by sign.
 */
internal fun isLoadFailure(handle: Long): Boolean =
    handle == LOAD_MODEL_NOT_FOUND || handle == LOAD_FAILED_MODEL ||
        handle == LOAD_OUT_OF_MEMORY || handle == LOAD_UNSUPPORTED_QUANTIZATION

// Return values of NativeBridge.loadProjector.
internal const val PROJECTOR_OK = 0
internal const val PROJECTOR_NOT_FOUND = -1
internal const val PROJECTOR_FAILED = -2

/**
 * The `ggml_type` id the fork expects in `llama_context_params.type_k`/`type_v`, or `0` to leave the
 * engine's default (F16) in place.
 *
 * The ids mirror the `ggml_type` enum in the pinned fork's `ggml.h` (`docs/08-improvement-plan.md`
 * §5.3 D5): `[Q8_0]` is upstream's 8-bit cache, `[PQ2_0M]` is Prism's 2-bit min/max codec and is
 * KV-cache-only. `0` is not a valid cache type (it is F32 in ggml), so the native side treats it as
 * "unset" rather than as a request (`GGML_TYPE_F32`).
 */
internal fun KvCacheType?.nativeCode(): Int = when (this) {
    null, KvCacheType.F16 -> 0
    KvCacheType.Q8_0 -> 8      // GGML_TYPE_Q8_0
    KvCacheType.PQ2_0M -> 145  // GGML_TYPE_PQ2_0M, Prism min/max Q2_0 (KV-only)
}

/**
 * The tri-state `enable_thinking` the native template renderer expects (`docs/08-improvement-plan.md`
 * §5 D2): `-1` leaves the template's own default in place (thinking on for a reasoning model), `0`
 * turns thinking off and `1` forces it on. A `null` [SamplingParams.enableThinking] maps to unset.
 */
internal fun Boolean?.thinkingNativeCode(): Int = when (this) {
    null -> -1
    false -> 0
    true -> 1
}

/**
 * The JNI surface over the PrismML llama.cpp fork (`droidllm_jni.cpp`) that the engines drive.
 *
 * It is a separate interface purely so the engine can be unit-tested on the JVM: [NativeBridge] is
 * the only thing that loads a native library, so a fake lets the engine's result mapping, stop
 * handling and stats run as plain JVM tests (`docs/04-engine-api.md` §7).
 *
 * Every method mirrors a `extern "C"` entry point 1:1 and returns a status, never throwing across
 * JNI (`docs/00-architecture.md` §3).
 */
internal interface NativeEngine {

    /**
     * Loads the model from [paths] (one entry, or N shard-ordered entries for a split model) and
     * returns the opaque session handle, or one of the `LOAD_*` codes ([isLoadFailure]).
     *
     * [descriptors] is parallel to [paths] (`docs/00-architecture.md` §3): a non-negative entry is
     * that location's already-open descriptor and is read directly, while `-1` reads the path. A
     * content-URI model only reaches the native side this way — its file is not readable by the
     * app's uid — and a descriptor only works for a single-file model.
     *
     * [nThreads]/[nThreadsBatch]/[nGpuLayers] of `0` (or less) ask the native side for its own
     * defaults.
     *
     * [kvTypeK]/[kvTypeV] are native codes ([nativeCode]); `0` leaves the engine default (F16).
     */
    fun loadModel(
        paths: Array<String>,
        descriptors: IntArray,
        contextLength: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nGpuLayers: Int,
        kvTypeK: Int,
        kvTypeV: Int,
    ): Long

    /**
     * Loads the vision projector for the model behind [handle], leaving the LM in place
     * (`docs/04-engine-api.md` §1). Returns a `PROJECTOR_*` code.
     */
    fun loadProjector(
        handle: Long,
        paths: Array<String>,
        offloadToGpu: Boolean,
        imageMaxTokens: Int,
    ): Int

    /** Frees the projector behind [handle]. Safe when none is loaded. */
    fun unloadProjector(handle: Long)

    /** Releases the model behind [handle]. Safe on a handle of `0`. */
    fun freeModel(handle: Long)

    /** Requests cancellation of the generation running on [handle]. */
    fun cancel(handle: Long)

    /**
     * Runs one full prompt/response cycle, streaming decoded pieces to [sink]. Returns a
     * `RESULT_*` code.
     *
     * [roles] and [contents] are parallel and describe the conversation oldest-first; the native
     * side renders all of them through [chatTemplate], so the model sees the whole conversation
     * rather than a single turn (`docs/04-engine-api.md` §1).
     *
     * [enableThinking] is the tri-state `enable_thinking` ([thinkingNativeCode]) the model's own
     * template consumes (`docs/08-improvement-plan.md` §5 D2).
     */
    fun generate(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int

    /**
     * Runs one full multimodal prompt/response cycle (`docs/04-engine-api.md` §2). [roles] and
     * [contents] describe the conversation as in [generate]; [images] holds one RGBA_8888 buffer
     * per attached image, sized by [widths]/[heights], and the native side places their markers in
     * the last turn. Returns a `RESULT_*` code.
     */
    fun generateMultimodal(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        images: Array<ByteArray>,
        widths: IntArray,
        heights: IntArray,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int

    /** Prompt tokens evaluated by the most recent [generate] on [handle]. */
    fun promptTokens(handle: Long): Int

    /**
     * Whether the model behind [handle] ships a template that honours `enable_thinking`, so the UI
     * can offer the Thinking toggle only where it does something (`docs/08-improvement-plan.md` §5
     * D2). False when the model has no usable template.
     */
    fun supportsThinking(handle: Long, chatTemplate: String?): Boolean

    /**
     * The human-readable message for the last native failure, for logs, or `null` when the native
     * side could not build it — only while reporting the out-of-memory it was already failing with.
     */
    fun lastError(): String?
}

/**
 * Receives one decoded piece from the native decode loop. Returning `false` stops generation
 * (`docs/00-architecture.md` §3).
 *
 * The method name and signature are load-bearing: `droidllm_jni.cpp` resolves `onToken` with the
 * JNI signature `([BI)Z` on the runtime class of the object passed to [NativeEngine.generate] and
 * caches that method id on the session, so every call on a given session must pass a sink of the
 * same type.
 */
internal fun interface TokenSink {
    fun onToken(bytes: ByteArray, tokenId: Int): Boolean
}

/**
 * Production [NativeEngine] over the pinned PrismML fork build. The JVM method names here must match
 * the `Java_com_droidllm_engine_impl_NativeBridge_*` symbols in `droidllm_jni.cpp`.
 */
internal object NativeBridge : NativeEngine {

    init {
        System.loadLibrary("droidllm_jni")
    }

    external override fun loadModel(
        paths: Array<String>,
        descriptors: IntArray,
        contextLength: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nGpuLayers: Int,
        kvTypeK: Int,
        kvTypeV: Int,
    ): Long

    external override fun loadProjector(
        handle: Long,
        paths: Array<String>,
        offloadToGpu: Boolean,
        imageMaxTokens: Int,
    ): Int

    external override fun unloadProjector(handle: Long)

    external override fun freeModel(handle: Long)

    external override fun cancel(handle: Long)

    external override fun generate(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int

    external override fun generateMultimodal(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        images: Array<ByteArray>,
        widths: IntArray,
        heights: IntArray,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int

    external override fun promptTokens(handle: Long): Int

    external override fun supportsThinking(handle: Long, chatTemplate: String?): Boolean

    external override fun lastError(): String?
}

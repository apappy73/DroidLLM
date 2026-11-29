package com.droidllm.core.model

/**
 * The GGUF file set the engine opens for one side of a plan (`docs/02-router.md` §4).
 *
 * One entry for a single-file model, N for a split one. [paths] is the shard-ordered list llama.cpp
 * expects; [totalBytes] feeds the memory estimator (`docs/04-engine-api.md` §5).
 */
data class ModelFiles(val files: List<ModelFile>) {
    /** Paths in shard order (`split.no`), as llama.cpp requires for a split model. */
    val paths: List<String> get() = files.sortedBy(ModelFile::orderIndex).map(ModelFile::localPath)

    val totalBytes: Long get() = files.sumOf(ModelFile::sizeBytes)
}

/**
 * What the router decided (`docs/02-router.md` §4) — the single object the engine layer executes and
 * the UI displays. The UI never sees `TextEngine` vs `VisionEngine`, only this.
 */
sealed interface EnginePlan {

    /**
     * Non-fatal notes carried alongside the plan, e.g. `W_UNKNOWN_QUANT`
     * ([RouterWarning]). A warning never blocks a usable plan (`docs/02-router.md` §2).
     */
    val warnings: List<RouterWarning>

    /** Text-only decode; the LM's quant format is not gated here (build capability, `docs/02-router.md` §2). */
    data class Text(
        val lm: ModelFiles,
        val contextLength: Int,
        val chatTemplate: String?,
        override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan

    /**
     * Multimodal decode: the LM plus an allowlisted, architecture-matched `mmproj`. The projector is a
     * separate file set so it can be unloaded on its own under memory pressure (`docs/04-engine-api.md` §1).
     */
    data class Vision(
        val lm: ModelFiles,
        val projector: ModelFiles,
        val projectorType: String,
        val contextLength: Int,
        val chatTemplate: String?,
        override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan

    /** No usable plan; [error] is a specific, actionable [RouterError] (`docs/02-router.md` §5). */
    data class Unsupported(
        val error: RouterError,
        override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan
}

/** Non-fatal router notes (`docs/02-router.md` §5). */
enum class RouterWarning(val code: String) {
    /** A tensor type id was absent from [GgmlType]; warn and allow the user to try (`docs/01-gguf-parser.md` §3.2). */
    UNKNOWN_QUANT("W_UNKNOWN_QUANT"),
}

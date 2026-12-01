package com.droidllm.core.model

import java.time.Instant
import java.util.Locale

/**
 * A model the app knows about locally — a language model, or a projector linked to one
 * (`docs/03-sources-and-store.md` §7, `models` table).
 *
 * A projector is itself a [LocalModel] joined through [projectorModelId], so the UI can manage it
 * independently and the engine can unload it first under memory pressure.
 */
data class LocalModel(
    /** Primary key; `0` means "not yet persisted". */
    val id: Long = 0L,
    val displayName: String,
    val sourceType: SourceType,
    /** `null` for locally imported files that never came from a repository. */
    val repoId: RepoId? = null,
    /** Source revision/branch the files were taken from; `null` for local imports. */
    val revision: String? = null,
    /** `general.architecture` from the parsed header. */
    val architecture: String? = null,
    /** `<arch>.context_length`. */
    val contextLength: Int? = null,
    /** `tokenizer.chat_template`. */
    val chatTemplate: String? = null,
    /** Set once the model is paired with a vision projector. */
    val hasVision: Boolean = false,
    /** True when any file uses a PrismML fork-only format (`PQ2_0` / `PTQ1_0`). */
    val prismFormats: Boolean = false,
    /** `clip.projector_type` when this row *is* a projector. */
    val projectorType: String? = null,
    /** Links an LM to the [LocalModel] row of its paired projector. */
    val projectorModelId: Long? = null,
    /** Whole-model size; the sum of [files] sizes once known. */
    val sizeBytes: Long = 0L,
    /** Whole-model hash, set only when the model is a single file. */
    val sha256: String? = null,
    val license: License? = null,
    val state: ModelState = ModelState.DISCOVERED,
    /** Human-readable reason when [state] is [ModelState.ERROR]. */
    val error: String? = null,
    val createdAt: Instant? = null,
    val updatedAt: Instant? = null,
    /** Ordered files: one for a single-file model, N for a split one. */
    val files: List<ModelFile> = emptyList(),
)

/**
 * The name worth showing for a GGUF whose header reports [generalName] (`general.name`).
 *
 * Some exports carry a placeholder (`"model"`, `"export"`) or a bare build hash there, which reads
 * worse in the library than the file or repository name (`docs/06-ux-flows.md` §4). Returns the
 * trimmed name when it identifies the model, or `null` so the caller keeps its own fallback.
 */
fun meaningfulModelName(generalName: String?): String? {
    val name = generalName?.trim().orEmpty()
    if (name.isEmpty()) return null
    if (name.lowercase(Locale.ROOT) in PLACEHOLDER_MODEL_NAMES) return null
    if (HASH_LIKE_NAME.matches(name)) return null
    return name
}

/** Names a conversion tool writes into `general.name` when it has nothing better; never shown. */
private val PLACEHOLDER_MODEL_NAMES = setOf(
    "model", "export", "gguf", "unknown", "unnamed", "untitled", "none", "null", "test", "output", "converted",
)

/** A bare hex digest (no letters past `f`), e.g. a commit or export id rather than a name. */
private val HASH_LIKE_NAME = Regex("^[0-9a-fA-F]{7,}$")

package com.droidllm.core.model

/**
 * The v1 projector allowlist and pairing matrix — the single source of truth
 * (`docs/02-router.md` §3, `docs/03-sources-and-store.md` §6).
 *
 * These rows mirror the table in `docs/02-router.md` §3 exactly. The Phase 2 router reads the same
 * map for its `E_PROJECTOR_TYPE_UNSUPPORTED` / `E_PROJECTOR_ARCH_MISMATCH` gates and the pairing
 * heuristic below reads it to pick a projector, so a family can never be "supported" in one place
 * and refused in another. Widening v1 means adding a row here — no engine change.
 */
object ProjectorSupport {

    /** `clip.projector_type` → the LM `general.architecture` values that projector may pair with. */
    private val MATRIX: Map<String, Set<String>> = mapOf(
        // Device-verified end-to-end on the PrismML Bonsai release (`docs/07-phase0-spike.md` §11.5 C1–C3),
        // which reports `general.architecture = qwen35`; a stock Qwen3-VL LM reports `qwen3vl` and shares
        // this projector family (value captured from a real file).
        "qwen3vl_merger" to setOf("qwen35", "qwen3vl"),
        // Captured from real files: a Qwen2.5-VL LM reports `qwen2vl` with a `qwen2.5vl_merger` mmproj.
        "qwen2.5vl_merger" to setOf("qwen2vl"),
        // Legacy row, kept for older Qwen2-VL files that still emit `qwen2vl_merger`.
        "qwen2vl_merger" to setOf("qwen2vl", "qwen2.5vl"),
        // Allowlisted; fixture still pending, so verify the exact arch string at the pinned commit.
        "gemma3" to setOf("gemma3"),
        // LFM3-VL is ported into the pinned fork as a build patch
        // (`engine/impl/llamacpp-patches/lfm3.patch`); its mmproj carries the family under
        // `clip.vision.projector_type` (docs/01-gguf-parser.md §10.4).
        "lfm3vl" to setOf("lfm3"),
        // Unlimited-OCR-2 is ported into the pinned fork as a build patch
        // (`engine/impl/llamacpp-patches/unlimited-ocr2.patch`); its mmproj reports
        // `clip.projector_type = deepseekocr` (value captured from the real file).
        "deepseekocr" to setOf("unlimited-ocr2"),
        // MiniCPM-V's legacy resampler projector (`clip.minicpmv_version` picks the slice). Its text
        // tower is a MiniCPM LM (`minicpm` for the 2.x releases, `minicpm3` for V-4.0) or `llama` for
        // the Llama3-V 2.5 release (values from `tools/mtmd/legacy-models/`).
        "resampler" to setOf("minicpm", "minicpm3", "llama"),
        // MiniCPM-V 4.6 / 4.7 / MiniCPM-OCR-1.0 are native to the pinned fork. 4.6 and the OCR model
        // share a Qwen3.5 text tower and 4.7 may ship its MoE variant (values from `conversion/minicpm.py`).
        "minicpmv4_6" to setOf("qwen35"),
        "minicpmv4_7" to setOf("qwen35", "qwen35moe"),
        "minicpm_ocr_1_0" to setOf("qwen35"),
    )

    /** The projector families this build can load. */
    val supportedTypes: Set<String> get() = MATRIX.keys

    /** True when [projectorType] is allowlisted (not refused as `E_PROJECTOR_TYPE_UNSUPPORTED`). */
    fun isSupported(projectorType: String?): Boolean = projectorType != null && MATRIX.containsKey(projectorType)

    /**
     * True when [projectorType] is allowlisted *and* its family maps to [architecture] — the pairing
     * check a `clip.projector_type`-bearing file must pass (`E_PROJECTOR_ARCH_MISMATCH` otherwise).
     */
    fun pairsWith(projectorType: String?, architecture: String?): Boolean {
        if (projectorType == null || architecture == null) return false
        return architecture in MATRIX[projectorType].orEmpty()
    }
}

/**
 * A projector file offered for pairing (`docs/03-sources-and-store.md` §6), carrying whatever is
 * known about it before it is used.
 *
 * [projectorType] is `null` while the file has only been *listed* — a remote sibling the browser
 * shows before download, or a local file not yet parsed. Once the header is parsed it holds
 * `clip.projector_type`, which lets the allowlist gate decide authoritatively.
 */
data class ProjectorCandidate(
    /** The local `models`/`files` row id, or any caller-chosen id for a remote file; `0` if unused. */
    val id: Long = 0L,
    val fileName: String,
    /** `clip.projector_type` once parsed; `null` while only known by name. */
    val projectorType: String? = null,
)

/**
 * The outcome of [select] (`docs/03-sources-and-store.md` §6 step 3).
 */
sealed interface ProjectorPairing {

    /** Exactly one candidate matched — the UI preselects it. */
    data class Preselected(val candidate: ProjectorCandidate) : ProjectorPairing

    /** Several matched — the UI shows a picker. */
    data class Multiple(val candidates: List<ProjectorCandidate>) : ProjectorPairing

    /** None matched — the UI shows `E_MISSING_PROJECTOR` guidance with the sibling offered. */
    data object Missing : ProjectorPairing

    companion object {

        /**
         * Chooses the projector for a vision LM, `[architecture]` = the LM's `general.architecture`
         * and `[modelName]` = the name shown/sibling base name.
         *
         * A candidate whose `clip.projector_type` is known is judged by the allowlist + pairing
         * matrix ([ProjectorSupport]) — the authoritative check. While nothing is parsed yet (the
         * browser lists siblings before download) the type is unknown, so the pick falls back to name
         * affinity ([nameAffinity]); if no sibling is name-affine the listed set is used as-is, since
         * a lone `mmproj` in a repo is its projector.
         */
        fun select(
            architecture: String?,
            modelName: String?,
            candidates: List<ProjectorCandidate>,
        ): ProjectorPairing {
            val typed = candidates.filter { it.projectorType != null }
            if (typed.isNotEmpty()) {
                return settle(typed.filter { ProjectorSupport.pairsWith(it.projectorType, architecture) })
            }
            val affine = candidates.filter { nameAffinity(it.fileName, modelName) }
            return settle(affine.ifEmpty { candidates })
        }

        private fun settle(matched: List<ProjectorCandidate>): ProjectorPairing = when (matched.size) {
            0 -> ProjectorPairing.Missing
            1 -> ProjectorPairing.Preselected(matched.single())
            else -> ProjectorPairing.Multiple(matched)
        }
    }
}

/**
 * Best-effort heuristic 1 (`docs/03-sources-and-store.md` §6): does the candidate filename look like
 * the projector for [modelName]? Both are reduced to lowercased alphanumeric tokens with the noise
 * words dropped, and a match is any shared token — enough to spot `mmproj-Qwen3-VL-4B-f16.gguf`
 * beside `Qwen3-VL-4B-Q4_K_M.gguf`. It is deliberately loose: the authoritative check is the parsed
 * `clip.projector_type`.
 */
private fun nameAffinity(fileName: String, modelName: String?): Boolean {
    val model = tokens(modelName)
    val candidate = tokens(fileName)
    return model.isNotEmpty() && candidate.isNotEmpty() && model.any(candidate::contains)
}

/** Filename base-name tokens, with the filename/extension/format noise removed. */
private fun tokens(name: String?): Set<String> {
    if (name.isNullOrBlank()) return emptySet()
    return name.substringAfterLast('/').substringAfterLast('\\')
        .lowercase()
        .split(NON_ALPHANUMERIC)
        .filterNot { it.isEmpty() || it in NOISE_TOKENS }
        .toSet()
}

private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

/** Tokens that carry no model identity, so they must not create a false name affinity. */
private val NOISE_TOKENS = setOf("gguf", "mmproj", "f16", "f32", "bf16", "fp16", "fp32")

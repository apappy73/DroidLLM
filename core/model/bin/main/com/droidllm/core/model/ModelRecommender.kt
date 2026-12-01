package com.droidllm.core.model

/**
 * One entry in the built-in starter list (`docs/08-improvement-plan.md` §2 A4).
 *
 * A new user has no idea which of the thousands of GGUF files on Hugging Face will run on their
 * phone, so the app ships a short, hand-picked list of known-good models — a few small text models
 * and one small VLM — and marks each one with whether it fits the current device.
 *
 * Only [sizeBytes] / [projectorBytes] matter to the recommendation; every other field exists so the
 * UI can show the entry and, when tapped, jump straight to the right repository file.
 */
data class StarterModel(
    /** `owner/name` on [sourceType]. */
    val repoId: RepoId,
    /** What the card calls it, e.g. `Qwen2.5 0.5B Instruct`. */
    val displayName: String,
    /** A one-line "what is this for" caption. */
    val blurb: String,
    /** The single GGUF file to download. */
    val fileName: String,
    /** [fileName]'s byte size, so the fit check needs no network round-trip. */
    val sizeBytes: Long,
    /** Short quantisation label for display, e.g. `Q4_K_M`. */
    val quantization: String,
    val sourceType: SourceType = SourceType.HUGGING_FACE,
    /** `mmproj` companion file, when the model is a VLM; `null` for text models. */
    val projectorFileName: String? = null,
    /** [projectorFileName]'s byte size; `0` for text models. */
    val projectorBytes: Long = 0L,
) {
    /** True when the entry needs an `mmproj` companion, i.e. it is a vision model. */
    val vision: Boolean get() = projectorFileName != null

    /** Everything that must be resident for the model: the LM file plus any projector weights. */
    val totalBytes: Long get() = sizeBytes + projectorBytes
}

/**
 * A [StarterModel] judged against one [DeviceProfile] (`docs/08-improvement-plan.md` §2 A4).
 *
 * [fits] is the answer to "can I run this?"; [requiredBytes] is the estimated resident memory the
 * model needs at [contextLength]. When [fits] is false it is the *smallest* context's cost
 * ([MemoryEstimator.MIN_CONTEXT_LENGTH]), i.e. the floor below which the device can never run it —
 * which is what "needs ~X GB" on the card reports.
 */
data class ModelSuggestion(
    val model: StarterModel,
    /** Whether the device holds the model at [contextLength]. */
    val fits: Boolean,
    /** The context the model would load with: the fitting one when [fits], else the minimum tried. */
    val contextLength: Int,
    /** [MemoryEstimator]'s estimated resident bytes at [contextLength]. */
    val requiredBytes: Long,
)

/**
 * Judges the built-in starter list against a device (`docs/08-improvement-plan.md` §2 A4).
 *
 * The estimate reuses [MemoryEstimator] — the same maths the router uses to decide a load — so the
 * "fits" badge the user sees before downloading agrees with what happens when they press load.
 * Nothing here touches the network or the filesystem: it is a pure function of the file sizes and
 * [DeviceProfile.availableRamBytes].
 */
object ModelRecommender {

    /**
     * The hand-picked starter list. Repo ids, file names and byte sizes are the ones the project has
     * already verified (the 0.5B and the `prism-ml` vision pair are the repo's own captured fixtures,
     * `testdata/fixtures/`); the 1.5B / 3B sizes come from the Hugging Face file API so the fit check
     * is exact without a download.
     */
    val STARTER_MODELS: List<StarterModel> = listOf(
        StarterModel(
            repoId = RepoId("Qwen", "Qwen2.5-0.5B-Instruct-GGUF"),
            displayName = "Qwen2.5 0.5B Instruct",
            blurb = "Tiny and quick — the safest first download.",
            fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            sizeBytes = 491_400_032,
            quantization = "Q4_K_M",
        ),
        StarterModel(
            repoId = RepoId("Qwen", "Qwen2.5-1.5B-Instruct-GGUF"),
            displayName = "Qwen2.5 1.5B Instruct",
            blurb = "Noticeably smarter, still comfortable on a mid-range phone.",
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            sizeBytes = 1_117_320_736,
            quantization = "Q4_K_M",
        ),
        StarterModel(
            repoId = RepoId("Qwen", "Qwen2.5-3B-Instruct-GGUF"),
            displayName = "Qwen2.5 3B Instruct",
            blurb = "Best quality of the text starters — wants a roomy device.",
            fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
            sizeBytes = 2_104_932_768,
            quantization = "Q4_K_M",
        ),
        StarterModel(
            repoId = RepoId("prism-ml", "Ternary-Bonsai-2-4B-gguf"),
            displayName = "Ternary Bonsai 2 4B (vision)",
            blurb = "Reads images as well as text; ships with its projector.",
            fileName = "Ternary-Bonsai-2-4B-PQ2_0.gguf",
            sizeBytes = 1_146_465_120,
            quantization = "PQ2_0",
            projectorFileName = "Ternary-Bonsai-2-4B-mmproj-Q8_0.gguf",
            projectorBytes = 366_894_624,
        ),
    )

    /**
     * Every starter model annotated for [device], best first: the ones that fit, smallest to largest,
     * ahead of the ones that do not (`docs/08-improvement-plan.md` §2 A4). Callers that only want the
     * "Recommended" shelf keep the leading `[ModelSuggestion.fits]` entries.
     *
     * [contextLength] is the window to judge against; it defaults to the router's own
     * [DEFAULT_CONTEXT_LENGTH] so the badge matches a default load.
     */
    fun suggest(
        device: DeviceProfile,
        contextLength: Int = DEFAULT_CONTEXT_LENGTH,
    ): List<ModelSuggestion> = STARTER_MODELS
        .map { suggestion(device, it, contextLength) }
        .sortedWith(compareByDescending<ModelSuggestion> { it.fits }.thenBy { it.requiredBytes })

    /** Judges one [model] against [device] at [contextLength], without touching the starter list. */
    fun suggestion(
        device: DeviceProfile,
        model: StarterModel,
        contextLength: Int = DEFAULT_CONTEXT_LENGTH,
    ): ModelSuggestion {
        val fitting = MemoryEstimator.fittingContextLength(
            lmBytes = model.sizeBytes,
            vision = model.vision,
            projectorBytes = model.projectorBytes,
            requested = contextLength,
            availableRamBytes = device.availableRamBytes,
        )
        // No fitting context: report the floor cost so the card can say how much more is needed.
        val context = fitting ?: MemoryEstimator.MIN_CONTEXT_LENGTH
        return ModelSuggestion(
            model = model,
            fits = fitting != null,
            contextLength = context,
            requiredBytes = estimateBytes(
                sizeBytes = model.sizeBytes,
                vision = model.vision,
                projectorBytes = model.projectorBytes,
                contextLength = context,
            ),
        )
    }

    /**
     * A quick yes/no for one downloadable file (or LM + projector pair) — the fits badge on a remote
     * row and in the file dialog, where the starter list is not involved
     * (`docs/08-improvement-plan.md` §2 A4).
     */
    fun fits(
        device: DeviceProfile,
        sizeBytes: Long,
        vision: Boolean = false,
        projectorBytes: Long = 0L,
        contextLength: Int = DEFAULT_CONTEXT_LENGTH,
    ): Boolean = MemoryEstimator.fittingContextLength(
        lmBytes = sizeBytes,
        vision = vision,
        projectorBytes = projectorBytes,
        requested = contextLength,
        availableRamBytes = device.availableRamBytes,
    ) != null

    /** Estimated resident bytes for a download that has not happened yet — the dialog's "~X GB". */
    fun estimateBytes(
        sizeBytes: Long,
        vision: Boolean = false,
        projectorBytes: Long = 0L,
        contextLength: Int = DEFAULT_CONTEXT_LENGTH,
    ): Long = MemoryEstimator.estimate(
        lmBytes = sizeBytes,
        contextLength = contextLength,
        vision = vision,
        projectorBytes = projectorBytes,
    )
}

package com.droidllm.core.model

/**
 * The router failure catalog (`docs/02-router.md` §5).
 *
 * Every failure carries the specific, actionable copy the UI shows — never a generic "load failed".
 * [code] is the stable identifier used in logs and tests; the message strings here are the defaults
 * the catalog prescribes.
 */
sealed interface RouterError {

    /** Stable catalog code, e.g. `E_AUDIO_PROJECTOR`. */
    val code: String

    /** Actionable, user-facing message (`docs/02-router.md` §5). */
    val message: String

    /** `clip.projector_type` is not in the allowlist (`ProjectorSupport`). */
    data object ProjectorTypeUnsupported : RouterError {
        override val code = "E_PROJECTOR_TYPE_UNSUPPORTED"
        override val message =
            "This projector type isn't supported yet. Try a Qwen3-VL, Qwen2-VL or Gemma3 vision model."
    }

    /** The projector's family does not map to the LM's `general.architecture`. */
    data object ProjectorArchMismatch : RouterError {
        override val code = "E_PROJECTOR_ARCH_MISMATCH"
        override val message =
            "This projector doesn't match the language model. Download the matching mmproj for it."
    }

    /** The projector is for audio input only. */
    data object AudioProjector : RouterError {
        override val code = "E_AUDIO_PROJECTOR"
        override val message = "This projector is for audio input, which isn't supported."
    }

    /** A projector is present but carries neither a vision nor an audio encoder flag. */
    data object ProjectorUnknown : RouterError {
        override val code = "E_PROJECTOR_UNKNOWN"
        override val message = "Can't tell what this projector does; it may be incompatible."
    }

    /**
     * A vision model was selected with no projector. Raised by the import/pairing flow
     * (`docs/03-sources-and-store.md` §6, `docs/06-ux-flows.md` §2) — [ModelRouter.route] never
     * returns it, since a plan without a projector is a valid text plan.
     */
    data object MissingProjector : RouterError {
        override val code = "E_MISSING_PROJECTOR"
        override val message = "This vision model needs its projector file."
    }

    /** One or more split shards are absent. [missingParts] holds 0-based `split.no` indices. */
    data class SplitIncomplete(val missingParts: List<Int>, val totalParts: Int) : RouterError {
        override val code = "E_SPLIT_INCOMPLETE"
        override val message: String = run {
            val parts = missingParts.joinToString(", ") { (it + 1).toString() }
            val noun = if (missingParts.size == 1) "part" else "parts"
            "This model is missing $noun $parts of $totalParts."
        }
    }

    /** The memory estimate exceeds the device's available RAM. */
    data class InsufficientMemory(val neededBytes: Long, val availableBytes: Long) : RouterError {
        override val code = "E_INSUFFICIENT_MEMORY"
        override val message = "Not enough memory to load this model (~${gigabytes(neededBytes)} GB needed)."
    }
}

/** Formats [bytes] as GB with one decimal, e.g. `3.4`, in a locale-independent way. */
private fun gigabytes(bytes: Long): String =
    String.format(java.util.Locale.ROOT, "%.1f", bytes / 1_073_741_824.0)

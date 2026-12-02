package com.droidllm.core.model

/**
 * Everything the router needs about one model (`docs/02-router.md` §1): the validated [model] and its
 * ordered files, the parsed LM header ([lmInfo]), the optional paired [projector] and its parsed
 * header ([projectorInfo]), and the device facts.
 *
 * [lmInfo] / [projectorInfo] are the parsed `GgufInfo`s — `route` reads `clip.has_vision_encoder` and
 * `clip.has_audio_encoder` from [projectorInfo], so a projector whose header has not been parsed is
 * refused with [RouterError.ProjectorUnknown] rather than guessed at.
 */
data class RouteRequest(
    val model: LocalModel,
    val device: DeviceProfile,
    val lmInfo: GgufInfo? = null,
    val projector: LocalModel? = null,
    val projectorInfo: GgufInfo? = null,
)

/** Context length used when neither the header nor the store row records one (`docs/01-gguf-parser.md` §8.7). */
const val DEFAULT_CONTEXT_LENGTH: Int = 4096

/**
 * Turns a validated model into an [EnginePlan] (`docs/02-router.md` §2). Pure: no I/O, no device
 * access — the caller supplies [DeviceProfile] and the parsed headers.
 *
 * The plan covers vision-vs-text, capability gating, pairing validation and (for vision) memory
 * feasibility. It deliberately does **not** gate text on quantization: an unrecognized tensor type is
 * a [RouterWarning.UNKNOWN_QUANT] warning, and the shipped build may still load it.
 */
object ModelRouter {

    /**
     * @param tryAnyway when `true`, a vision model the [MemoryEstimator] says does not fit is still
     *   planned at the smallest useful context instead of being refused, so the user can attempt the
     *   load and fall back to a real engine error if the device truly cannot hold it. The estimate is
     *   uncalibrated (`docs/04-engine-api.md` §5), so this is the "Try anyway" escape hatch
     *   (`docs/08-improvement-plan.md` §5 D4). Capability refusals (split, projector, arch) are never
     *   bypassed.
     */
    fun route(request: RouteRequest, tryAnyway: Boolean = false): EnginePlan {
        // A projector row lives in its own `models` entry, but filter defensively so a stray PROJECTOR
        // file on the LM row can never be handed to the LM path.
        val lmFiles = request.model.files.filterNot { it.role == FileRole.PROJECTOR }
        val warnings = warnings(request)

        incompleteSplit(lmFiles, request.lmInfo)?.let { return EnginePlan.Unsupported(it, warnings) }

        val contextLength = request.lmInfo?.contextLength
            ?: request.model.contextLength
            ?: DEFAULT_CONTEXT_LENGTH
        val chatTemplate = request.lmInfo?.chatTemplate ?: request.model.chatTemplate

        // No projector ⇒ text. A vision LM without its mmproj still decodes as text; the "needs a
        // projector" case is E_MISSING_PROJECTOR, raised by the pairing flow (`docs/03 §6`), not here.
        val projector = request.projector
            ?: return EnginePlan.Text(ModelFiles(lmFiles), contextLength, chatTemplate, warnings)

        val clip = request.projectorInfo?.projector
        if (clip?.hasAudioEncoder == true && !clip.hasVisionEncoder) {
            return EnginePlan.Unsupported(RouterError.AudioProjector, warnings)
        }
        if (clip?.hasVisionEncoder != true) {
            return EnginePlan.Unsupported(RouterError.ProjectorUnknown, warnings)
        }

        val projectorType = clip.projectorType ?: projector.projectorType
        if (projectorType == null || !ProjectorSupport.isSupported(projectorType)) {
            return EnginePlan.Unsupported(RouterError.ProjectorTypeUnsupported, warnings)
        }
        if (!ProjectorSupport.pairsWith(projectorType, request.lmInfo?.architecture ?: request.model.architecture)) {
            return EnginePlan.Unsupported(RouterError.ProjectorArchMismatch, warnings)
        }

        val lm = ModelFiles(lmFiles)
        val proj = ModelFiles(projector.files)
        // The declared context is a ceiling: a 256K `n_ctx` costs dozens of gigabytes of KV cache, so
        // the plan carries the largest context that actually fits the device.
        val fittingContextLength = MemoryEstimator.fittingContextLength(
            lmBytes = lm.totalBytes,
            vision = true,
            projectorBytes = proj.totalBytes,
            requested = contextLength,
            availableRamBytes = request.device.availableRamBytes,
        ) ?: if (tryAnyway) {
            // The estimate is uncalibrated, so honour the user's "Try anyway" at the smallest useful
            // context rather than refusing; a real load error still surfaces if it cannot hold it.
            minOf(contextLength, MemoryEstimator.MIN_CONTEXT_LENGTH)
        } else {
            return EnginePlan.Unsupported(
                RouterError.InsufficientMemory(
                    MemoryEstimator.estimate(
                        lmBytes = lm.totalBytes,
                        contextLength = MemoryEstimator.MIN_CONTEXT_LENGTH,
                        vision = true,
                        projectorBytes = proj.totalBytes,
                    ),
                    request.device.availableRamBytes,
                ),
                warnings,
            )
        }

        return EnginePlan.Vision(
            lm = lm,
            projector = proj,
            projectorType = projectorType,
            contextLength = fittingContextLength,
            chatTemplate = chatTemplate,
            warnings = warnings,
        )
    }

    /** `E_SPLIT_INCOMPLETE` when the shard set is missing parts, else `null` (`docs/02-router.md` §2). */
    private fun incompleteSplit(files: List<ModelFile>, info: GgufInfo?): RouterError.SplitIncomplete? {
        val split = info?.split ?: return null
        val present = files.map { it.orderIndex }.toSet()
        val missing = (0 until split.count).filterNot(present::contains)
        return if (missing.isEmpty()) null else RouterError.SplitIncomplete(missing, split.count)
    }

    /** The `W_UNKNOWN_QUANT` note, from every file's parsed histogram (`docs/02-router.md` §5). */
    private fun warnings(request: RouteRequest): List<RouterWarning> {
        val unknown = buildSet {
            request.lmInfo?.quantization?.unknownTypeIds?.let(::addAll)
            request.model.files.forEach { it.quantization?.unknownTypeIds?.let(::addAll) }
            request.projector?.files?.forEach { it.quantization?.unknownTypeIds?.let(::addAll) }
            request.projectorInfo?.quantization?.unknownTypeIds?.let(::addAll)
        }
        return if (unknown.isEmpty()) emptyList() else listOf(RouterWarning.UNKNOWN_QUANT)
    }
}

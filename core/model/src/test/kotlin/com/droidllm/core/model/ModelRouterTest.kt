package com.droidllm.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The `docs/02-router.md` §6 test matrix, plus the branches not exercised by it. */
class ModelRouterTest {

    // --- Text path -------------------------------------------------------------------------------------

    @Test
    fun `routes a text LM with a known quant to Text`() {
        val plan = routeText(GgmlType.Q4_K)
        assertTrue(plan is EnginePlan.Text, "expected Text, got $plan")
        assertEquals(listOf("/models/model.gguf"), (plan as EnginePlan.Text).lm.paths)
        assertEquals(emptyList<RouterWarning>(), plan.warnings)
    }

    @Test
    fun `routes an upstream Q2_0 text LM to Text`() {
        assertTrue(routeText(GgmlType.Q2_0) is EnginePlan.Text)
    }

    @Test
    fun `routes a PrismML PQ2_0 text LM to Text`() {
        assertTrue(routeText(GgmlType.PQ2_0) is EnginePlan.Text)
    }

    @Test
    fun `warns about an unknown tensor type but still plans`() {
        val plan = ModelRouter.route(
            RouteRequest(
                model = lm("llama"),
                device = device,
                lmInfo = info("llama", unknownTypeIds = setOf(9999)),
            )
        )
        assertTrue(plan is EnginePlan.Text, "expected Text, got $plan")
        assertEquals(listOf(RouterWarning.UNKNOWN_QUANT), plan.warnings)
    }

    // --- Vision path -----------------------------------------------------------------------------------

    @Test
    fun `routes a paired qwen3vl projector to Vision`() {
        val plan = routeVision(lmArch = "qwen35", projectorType = "qwen3vl_merger")
        assertTrue(plan is EnginePlan.Vision, "expected Vision, got $plan")
        assertEquals("qwen3vl_merger", (plan as EnginePlan.Vision).projectorType)
        assertEquals(listOf("/models/mmproj.gguf"), plan.projector.paths)
    }

    @Test
    fun `routes a paired qwen2vl projector to Vision`() {
        assertTrue(routeVision(lmArch = "qwen2vl", projectorType = "qwen2vl_merger") is EnginePlan.Vision)
    }

    @Test
    fun `routes a paired gemma3 projector to Vision`() {
        assertTrue(routeVision(lmArch = "gemma3", projectorType = "gemma3") is EnginePlan.Vision)
    }

    // --- Refusals --------------------------------------------------------------------------------------

    @Test
    fun `refuses a projector from another family as an arch mismatch`() {
        val plan = routeVision(lmArch = "qwen2vl", projectorType = "gemma3")
        assertEquals(EnginePlan.Unsupported(RouterError.ProjectorArchMismatch), plan)
    }

    @Test
    fun `refuses an audio-only projector`() {
        val plan = routeVision(
            lmArch = "qwen35",
            projectorType = "qwen3vl_merger",
            projectorInfo = clipInfo("qwen3vl_merger", hasVisionEncoder = false, hasAudioEncoder = true),
        )
        assertEquals(EnginePlan.Unsupported(RouterError.AudioProjector), plan)
    }

    @Test
    fun `refuses a projector with no encoder flags`() {
        val plan = routeVision(
            lmArch = "qwen35",
            projectorType = "qwen3vl_merger",
            projectorInfo = clipInfo("qwen3vl_merger", hasVisionEncoder = false),
        )
        assertEquals(EnginePlan.Unsupported(RouterError.ProjectorUnknown), plan)
    }

    @Test
    fun `refuses an unsupported projector family`() {
        val plan = routeVision(lmArch = "qwen35", projectorType = "llava_merger")
        val error = (plan as EnginePlan.Unsupported).error
        assertEquals(RouterError.ProjectorTypeUnsupported, error)
        assertEquals("E_PROJECTOR_TYPE_UNSUPPORTED", error.code)
    }

    @Test
    fun `refuses an incomplete split set`() {
        val plan = ModelRouter.route(
            RouteRequest(
                model = lm(
                    "llama",
                    files = listOf(
                        file("m-00001-of-00003.gguf", role = FileRole.SPLIT_PART, orderIndex = 0),
                        file("m-00002-of-00003.gguf", role = FileRole.SPLIT_PART, orderIndex = 1),
                    ),
                ),
                device = device,
                lmInfo = info("llama", split = SplitInfo(no = 0, count = 3, tensorsCount = 100)),
            )
        )
        val error = (plan as EnginePlan.Unsupported).error
        assertEquals(RouterError.SplitIncomplete(missingParts = listOf(2), totalParts = 3), error)
        assertEquals("This model is missing part 3 of 3.", error.message)
    }

    @Test
    fun `steps the context down when the declared one does not fit`() {
        val plan = ModelRouter.route(
            RouteRequest(
                model = lm("qwen35", files = listOf(file("model.gguf", sizeBytes = 5L * GB))),
                device = device,
                lmInfo = info("qwen35", contextLength = 262_144),
                projector = projectorRow("qwen3vl_merger"),
                projectorInfo = clipInfo("qwen3vl_merger"),
            )
        )
        assertTrue(plan is EnginePlan.Vision, "expected Vision, got $plan")
        assertEquals(8192, (plan as EnginePlan.Vision).contextLength)
    }

    @Test
    fun `keeps the declared context when it fits`() {
        val plan = routeVision(lmArch = "qwen35", projectorType = "qwen3vl_merger")
        assertTrue(plan is EnginePlan.Vision, "expected Vision, got $plan")
        assertEquals(4096, (plan as EnginePlan.Vision).contextLength)
    }

    @Test
    fun `refuses a vision plan that does not fit in memory`() {
        val plan = ModelRouter.route(
            RouteRequest(
                model = lm("qwen35", files = listOf(file("model.gguf", sizeBytes = 9L * GB))),
                device = device,
                lmInfo = info("qwen35"),
                projector = projectorRow("qwen3vl_merger"),
                projectorInfo = clipInfo("qwen3vl_merger"),
            )
        )
        val error = (plan as EnginePlan.Unsupported).error
        assertEquals("E_INSUFFICIENT_MEMORY", error.code)
        assertTrue(error.message.contains("GB needed"), "unexpected message: ${error.message}")
    }

    @Test
    fun `try-anyway plans the smallest context instead of refusing`() {
        // The same oversized model the test above refuses is planned when the user overrides the gate
        // (`docs/08-improvement-plan.md` §5 D4): it lands on the minimum context so the device has the
        // best chance of actually holding it.
        val plan = ModelRouter.route(
            RouteRequest(
                model = lm("qwen35", files = listOf(file("model.gguf", sizeBytes = 9L * GB))),
                device = device,
                lmInfo = info("qwen35"),
                projector = projectorRow("qwen3vl_merger"),
                projectorInfo = clipInfo("qwen3vl_merger"),
            ),
            tryAnyway = true,
        )
        assertTrue(plan is EnginePlan.Vision, "expected Vision, got $plan")
        assertEquals(MemoryEstimator.MIN_CONTEXT_LENGTH, (plan as EnginePlan.Vision).contextLength)
    }

    // --- Fixtures --------------------------------------------------------------------------------------

    private companion object {
        const val GB = 1_073_741_824L
    }

    private val device = DeviceProfile(totalRamBytes = 12 * GB, availableRamBytes = 8 * GB)

    private fun routeText(type: GgmlType) = ModelRouter.route(
        RouteRequest(model = lm("llama"), device = device, lmInfo = info("llama", types = setOf(type)))
    )

    private fun routeVision(
        lmArch: String,
        projectorType: String,
        projectorInfo: GgufInfo = clipInfo(projectorType),
    ) = ModelRouter.route(
        RouteRequest(
            model = lm(lmArch),
            device = device,
            lmInfo = info(lmArch),
            projector = projectorRow(projectorType),
            projectorInfo = projectorInfo,
        )
    )

    private fun lm(architecture: String, files: List<ModelFile> = listOf(file("model.gguf"))) = LocalModel(
        id = 1L,
        displayName = architecture,
        sourceType = SourceType.LOCAL,
        architecture = architecture,
        contextLength = 4096,
        files = files,
    )

    private fun projectorRow(type: String?) = LocalModel(
        id = 2L,
        displayName = "mmproj",
        sourceType = SourceType.LOCAL,
        projectorType = type,
        files = listOf(file("mmproj.gguf", sizeBytes = 500_000_000L, role = FileRole.PROJECTOR)),
    )

    private fun clipInfo(
        type: String?,
        hasVisionEncoder: Boolean = true,
        hasAudioEncoder: Boolean = false,
    ) = info(architecture = "clip", projector = ProjectorInfo(true, type, hasVisionEncoder, hasAudioEncoder))

    private fun file(
        name: String,
        sizeBytes: Long = 1_000_000_000L,
        role: FileRole = FileRole.MAIN,
        orderIndex: Int = 0,
    ) = ModelFile(role = role, orderIndex = orderIndex, fileName = name, localPath = "/models/$name", sizeBytes = sizeBytes)

    private fun info(
        architecture: String?,
        contextLength: Int? = 4096,
        chatTemplate: String? = "template",
        types: Set<GgmlType> = setOf(GgmlType.Q4_K),
        unknownTypeIds: Set<Int> = emptySet(),
        split: SplitInfo? = null,
        projector: ProjectorInfo? = null,
    ) = GgufInfo(
        header = GgufHeader(version = 3, tensorCount = 10, metadataKvCount = 10, alignment = 32),
        architecture = architecture,
        name = architecture,
        contextLength = contextLength,
        chatTemplate = chatTemplate,
        quantization = QuantizationInfo(
            typeHistogram = (types.map { it.id } + unknownTypeIds).associateWith { 1L },
            types = types,
            unknownTypeIds = unknownTypeIds,
            prismFormats = types.any { it == GgmlType.PQ2_0 || it == GgmlType.PTQ1_0 },
        ),
        split = split,
        projector = projector,
    )
}

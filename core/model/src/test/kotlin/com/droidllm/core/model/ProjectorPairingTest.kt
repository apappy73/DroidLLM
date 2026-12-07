package com.droidllm.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProjectorPairingTest {

    // --- ProjectorSupport (docs/02-router.md §3) -------------------------------------------------

    @Test
    fun `only the allowlisted families are supported`() {
        assertEquals(
            setOf(
                "qwen3vl_merger", "qwen2.5vl_merger", "qwen2vl_merger", "gemma3", "lfm3vl", "deepseekocr",
                "resampler", "minicpmv4_6", "minicpmv4_7", "minicpm_ocr_1_0",
            ),
            ProjectorSupport.supportedTypes,
        )
        assertTrue(ProjectorSupport.isSupported("qwen3vl_merger"))
        assertTrue(ProjectorSupport.isSupported("qwen2.5vl_merger"))
        assertTrue(ProjectorSupport.isSupported("gemma3"))
        assertTrue(ProjectorSupport.isSupported("lfm3vl"))
        assertTrue(ProjectorSupport.isSupported("deepseekocr"))
        assertTrue(ProjectorSupport.isSupported("resampler"))
        assertTrue(ProjectorSupport.isSupported("minicpmv4_6"))
        assertTrue(ProjectorSupport.isSupported("minicpmv4_7"))
        assertTrue(ProjectorSupport.isSupported("minicpm_ocr_1_0"))
        assertFalse(ProjectorSupport.isSupported("clip_audio"))
        assertFalse(ProjectorSupport.isSupported(null))
    }

    @Test
    fun `a projector pairs only with the architectures of its family`() {
        assertTrue(ProjectorSupport.pairsWith("qwen3vl_merger", "qwen35"))
        assertTrue(ProjectorSupport.pairsWith("qwen3vl_merger", "qwen3vl"))
        assertTrue(ProjectorSupport.pairsWith("qwen2.5vl_merger", "qwen2vl"))
        assertTrue(ProjectorSupport.pairsWith("qwen2vl_merger", "qwen2vl"))
        assertTrue(ProjectorSupport.pairsWith("qwen2vl_merger", "qwen2.5vl"))
        assertTrue(ProjectorSupport.pairsWith("gemma3", "gemma3"))
        assertTrue(ProjectorSupport.pairsWith("lfm3vl", "lfm3"))
        assertTrue(ProjectorSupport.pairsWith("deepseekocr", "unlimited-ocr2"))
        assertTrue(ProjectorSupport.pairsWith("resampler", "minicpm"))
        assertTrue(ProjectorSupport.pairsWith("resampler", "minicpm3"))
        assertTrue(ProjectorSupport.pairsWith("resampler", "llama"))
        assertTrue(ProjectorSupport.pairsWith("minicpmv4_6", "qwen35"))
        assertTrue(ProjectorSupport.pairsWith("minicpmv4_7", "qwen35"))
        assertTrue(ProjectorSupport.pairsWith("minicpmv4_7", "qwen35moe"))
        assertTrue(ProjectorSupport.pairsWith("minicpm_ocr_1_0", "qwen35"))

        assertFalse(ProjectorSupport.pairsWith("qwen3vl_merger", "gemma3"))
        assertFalse(ProjectorSupport.pairsWith("qwen2.5vl_merger", "qwen3vl"))
        assertFalse(ProjectorSupport.pairsWith("gemma3", "qwen35"))
        assertFalse(ProjectorSupport.pairsWith("lfm3vl", "lfm2"))
        assertFalse(ProjectorSupport.pairsWith("deepseekocr", "deepseek2ocr"))
        assertFalse(ProjectorSupport.pairsWith("resampler", "qwen35"))
        assertFalse(ProjectorSupport.pairsWith("minicpmv4_6", "minicpm3"))
        assertFalse(ProjectorSupport.pairsWith("qwen3vl_merger", null))
        assertFalse(ProjectorSupport.pairsWith(null, "qwen35"))
        assertFalse(ProjectorSupport.pairsWith("nothing", "qwen35"))
    }

    // --- select: parsed candidates are judged by the matrix -------------------------------------

    @Test
    fun `preselects the single parsed projector that pairs`() {
        val proj = ProjectorCandidate(id = 7L, fileName = "mmproj-F16.gguf", projectorType = "qwen3vl_merger")

        val pairing = ProjectorPairing.select("qwen35", "Qwen3-VL-4B-Q4_K_M.gguf", listOf(proj))

        assertEquals(ProjectorPairing.Preselected(proj), pairing)
    }

    @Test
    fun `a parsed projector of another family is not paired`() {
        val proj = ProjectorCandidate(fileName = "mmproj-f16.gguf", projectorType = "gemma3")

        assertEquals(ProjectorPairing.Missing, ProjectorPairing.select("qwen35", null, listOf(proj)))
    }

    @Test
    fun `a parsed but unsupported projector type is not paired`() {
        val proj = ProjectorCandidate(fileName = "mmproj-f16.gguf", projectorType = "clip_audio")

        assertEquals(ProjectorPairing.Missing, ProjectorPairing.select("qwen35", null, listOf(proj)))
    }

    @Test
    fun `offers a picker when several parsed projectors pair`() {
        val a = ProjectorCandidate(id = 1L, fileName = "qwen3vl-mmproj-F16.gguf", projectorType = "qwen3vl_merger")
        val b = ProjectorCandidate(id = 2L, fileName = "qwen3vl-mmproj-Q8_0.gguf", projectorType = "qwen3vl_merger")

        val pairing = ProjectorPairing.select("qwen35", null, listOf(a, b))

        assertEquals(ProjectorPairing.Multiple(listOf(a, b)), pairing)
    }

    @Test
    fun `an unparsed sibling is ignored once a parsed projector is present`() {
        val parsed = ProjectorCandidate(id = 1L, fileName = "mmproj-F16.gguf", projectorType = "qwen3vl_merger")
        val listed = ProjectorCandidate(fileName = "mmproj-other.gguf")

        val pairing = ProjectorPairing.select("qwen35", null, listOf(listed, parsed))

        assertEquals(ProjectorPairing.Preselected(parsed), pairing)
    }

    // --- select: before parsing, fall back to name affinity -------------------------------------

    @Test
    fun `narrows unparsed siblings by name affinity`() {
        val matching = ProjectorCandidate(fileName = "mmproj-Qwen3-VL-4B-f16.gguf")
        val other = ProjectorCandidate(fileName = "mmproj-other-f16.gguf")

        val pairing = ProjectorPairing.select(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(other, matching))

        assertEquals(ProjectorPairing.Preselected(matching), pairing)
    }

    @Test
    fun `falls back to the listed set when no sibling is name-affine`() {
        val only = ProjectorCandidate(fileName = "mmproj-f16.gguf")

        assertEquals(
            ProjectorPairing.Preselected(only),
            ProjectorPairing.select(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(only)),
        )
    }

    @Test
    fun `offers a picker when several unparsed siblings are equally plausible`() {
        val a = ProjectorCandidate(fileName = "mmproj-f16.gguf")
        val b = ProjectorCandidate(fileName = "mmproj-f32.gguf")

        assertEquals(
            ProjectorPairing.Multiple(listOf(a, b)),
            ProjectorPairing.select(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(a, b)),
        )
    }

    @Test
    fun `reports missing when there are no candidates`() {
        assertEquals(ProjectorPairing.Missing, ProjectorPairing.select("qwen35", "any.gguf", emptyList()))
    }
}

package com.droidllm.feature.library

import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.RepoId
import com.droidllm.core.model.SourceType
import com.droidllm.core.model.formatBytes
import com.droidllm.data.sources.RemoteModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryFilterTest {

    @Test
    fun `local filters recognize vision small and text query`() {
        val visionModel = LocalModel(
            displayName = "Qwen2-VL-2B",
            sourceType = SourceType.LOCAL,
            hasVision = true,
            sizeBytes = 1_600_000_000L,
            state = ModelState.READY,
        )

        assertTrue(matchesLocalModel(visionModel, "", RepositoryFilter.VISION))
        assertTrue(matchesLocalModel(visionModel, "qwen", RepositoryFilter.SMALL))
        assertFalse(matchesLocalModel(visionModel, "llama", RepositoryFilter.ALL))
    }

    @Test
    fun `remote filters recognize vision and coder repositories`() {
        val vision = RemoteModel(repoId = RepoId("team", "Qwen2-VL-2B-GGUF"))
        val coder = RemoteModel(repoId = RepoId("team", "DeepSeek-Coder-6.7B-GGUF"))

        assertTrue(matchesRemoteModel(vision, RepositoryFilter.VISION))
        assertTrue(matchesRemoteModel(vision, RepositoryFilter.SMALL))
        assertTrue(matchesRemoteModel(coder, RepositoryFilter.CODER))
        assertFalse(matchesRemoteModel(coder, RepositoryFilter.VISION))
    }

    @Test
    fun `byte labels use compact binary units`() {
        assertEquals("1.0 MB", formatBytes(1_048_576L))
        assertEquals("1.0 GB", formatBytes(1_073_741_824L))
    }

    @Test
    fun `quantisation is read back out of a remote file name`() {
        assertEquals("Q4_K_M", quantizationFromFileName("qwen3-4b-Q4_K_M.gguf"))
        assertEquals("Q8_0", quantizationFromFileName("subdir/model-Q8_0.gguf"))
        assertEquals("F16", quantizationFromFileName("mmproj-model-f16.gguf"))
        assertEquals("PTQ1_0", quantizationFromFileName("Ternary-Bonsai-2-4B-PTQ1_0.gguf"))
    }

    @Test
    fun `a file name without a quantisation label yields nothing`() {
        assertNull(quantizationFromFileName("llama-3.2-3b-instruct.gguf"))
        assertNull(quantizationFromFileName("model.gguf"))
    }
}

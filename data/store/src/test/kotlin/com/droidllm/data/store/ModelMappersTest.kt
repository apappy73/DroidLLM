package com.droidllm.data.store

import com.droidllm.core.model.DownloadJob
import com.droidllm.core.model.DownloadStatus
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.License
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.QuantizationInfo
import com.droidllm.core.model.RepoId
import com.droidllm.core.model.SourceType
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Round-trips every domain type through its Room row (`docs/03-sources-and-store.md` §7). */
class ModelMappersTest {

    @Test
    fun `model round-trips through its entity`() {
        val files = listOf(
            ModelFile(
                id = 11,
                modelId = 7,
                role = FileRole.MAIN,
                orderIndex = 0,
                fileName = "Qwen3-VL-8B-Q4_K_M.gguf",
                localPath = "/models/qwen3vl/Qwen3-VL-8B-Q4_K_M.gguf",
                sizeBytes = 4_812_301_568,
                sha256 = "a1b2c3",
                quantization = QuantizationInfo.fromHistogram(mapOf(2 to 5L, 142 to 9L)),
            ),
        )
        val model = LocalModel(
            id = 7,
            displayName = "Qwen3-VL 8B",
            sourceType = SourceType.HUGGING_FACE,
            repoId = RepoId("Qwen", "Qwen3-VL-8B-GGUF"),
            revision = "main",
            architecture = "qwen3vl",
            contextLength = 32768,
            chatTemplate = "{{ .Prompt }}",
            hasVision = true,
            prismFormats = true,
            projectorModelId = 8,
            sizeBytes = 4_812_301_568,
            sha256 = null,
            license = License("apache-2.0", "https://example.test/LICENSE", requiresAcceptance = true),
            state = ModelState.READY,
            createdAt = Instant.ofEpochMilli(1_000),
            updatedAt = Instant.ofEpochMilli(2_000),
            files = files,
        )

        val back = model.toEntity().toDomain(files.map { it.toEntity() })

        assertEquals(model, back)
    }

    @Test
    fun `file without a parsed histogram round-trips as null quantization`() {
        val file = ModelFile(
            id = 1,
            modelId = 2,
            role = FileRole.PROJECTOR,
            orderIndex = 0,
            fileName = "mmproj.gguf",
            localPath = "/models/mmproj.gguf",
            sizeBytes = 128,
        )

        val back = file.toEntity().toDomain()

        assertEquals(file, back)
        assertNull(back.quantization)
    }

    @Test
    fun `download job round-trips through its entity`() {
        val job = DownloadJob(
            id = 3,
            modelId = 1,
            fileId = 2,
            sourceUrl = "https://huggingface.co/Qwen/Qwen3-VL-8B-GGUF/resolve/main/x.gguf",
            bytesDownloaded = 512,
            totalBytes = 1024,
            etag = "abc123",
            status = DownloadStatus.PAUSED,
            updatedAt = Instant.ofEpochMilli(9_000),
        )

        assertEquals(job, job.toEntity().toDomain())
    }
}

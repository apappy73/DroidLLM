package com.droidllm.data.sources

import com.droidllm.core.model.ProjectorCandidate
import com.droidllm.core.model.ProjectorPairing
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Exercises the remote-side mmproj shortlisting (`docs/03-sources-and-store.md` §6.1). A remote
 * listing is unparsed, so these cover the name-affinity fallback only; the type/architecture check
 * is covered by `ProjectorPairingTest` and `LocalModelRepositoryTest`.
 */
class RemoteProjectorPairingTest {

    @Test
    fun `projectorCandidates keeps only the mmproj siblings`() {
        val files = listOf(
            file("Qwen3-VL-4B-Q4_K_M.gguf"),
            file("subdir/mmproj-Qwen3-VL-4B-f16.gguf", projector = true),
        )

        val candidates = files.projectorCandidates()

        assertEquals(listOf("subdir/mmproj-Qwen3-VL-4B-f16.gguf"), candidates.map { it.fileName })
        // Nothing is parsed yet, so every candidate is name-only.
        assertEquals(listOf<ProjectorCandidate>(ProjectorCandidate(fileName = "subdir/mmproj-Qwen3-VL-4B-f16.gguf")), candidates)
    }

    @Test
    fun `preselects the mmproj sibling that is name-affine`() {
        val matching = file("mmproj-Qwen3-VL-4B-f16.gguf", projector = true)
        val other = file("mmproj-other-f16.gguf", projector = true)

        val pairing = selectRemoteProjector(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(other, matching))

        assertEquals(
            ProjectorPairing.Preselected(ProjectorCandidate(fileName = "mmproj-Qwen3-VL-4B-f16.gguf")),
            pairing,
        )
    }

    @Test
    fun `offers a picker when several siblings are equally plausible`() {
        val a = file("mmproj-f16.gguf", projector = true)
        val b = file("mmproj-f32.gguf", projector = true)

        val pairing = selectRemoteProjector(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(a, b))

        assertEquals(
            ProjectorPairing.Multiple(
                listOf(
                    ProjectorCandidate(fileName = "mmproj-f16.gguf"),
                    ProjectorCandidate(fileName = "mmproj-f32.gguf"),
                ),
            ),
            pairing,
        )
    }

    @Test
    fun `reports missing when the repository has no mmproj`() {
        val pairing = selectRemoteProjector(null, "Qwen3-VL-4B-Q4_K_M.gguf", listOf(file("model-Q4_K_M.gguf")))

        assertEquals(ProjectorPairing.Missing, pairing)
    }

    private fun file(path: String, projector: Boolean = false): RemoteFile =
        RemoteFile(path, sizeBytes = 1, sha256 = null, isGguf = true, isProjectorCandidate = projector)
}

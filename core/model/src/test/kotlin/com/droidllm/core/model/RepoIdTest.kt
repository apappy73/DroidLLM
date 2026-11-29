package com.droidllm.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RepoIdTest {

    @Test
    fun `renders as owner slash name`() {
        assertEquals("Qwen/Qwen3-VL-4B-GGUF", RepoId("Qwen", "Qwen3-VL-4B-GGUF").toString())
    }

    @Test
    fun `parses a two-segment id`() {
        assertEquals(RepoId("Qwen", "Qwen3-VL-4B-GGUF"), RepoId.parse("Qwen/Qwen3-VL-4B-GGUF"))
    }

    @Test
    fun `ignores surrounding whitespace`() {
        assertEquals(RepoId("Qwen", "Qwen3-VL-4B-GGUF"), RepoId.parse("  Qwen/Qwen3-VL-4B-GGUF  "))
    }

    @Test
    fun `rejects ids that are not exactly owner slash name`() {
        assertNull(RepoId.parse("Qwen"))
        assertNull(RepoId.parse("Qwen/"))
        assertNull(RepoId.parse("/Qwen3-VL-4B-GGUF"))
        assertNull(RepoId.parse("a/b/c"))
        assertNull(RepoId.parse(""))
    }
}

package com.droidllm.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantTextTest {

    @Test
    fun `reasoning is separated from the answer`() {
        val result = splitAssistantText("<think>private notes</think>\n**Answer**")

        assertEquals("private notes", result.reasoning)
        assertEquals("**Answer**", result.answer)
    }

    @Test
    fun `an open streamed think block stays out of the answer`() {
        val result = splitAssistantText("Earlier answer\n<think>still reasoning")

        assertEquals("Earlier answer", result.answer)
        assertEquals("still reasoning", result.reasoning)
    }

    @Test
    fun `markdown parser preserves fenced code and recognizes structure`() {
        val blocks = parseMarkdown(
            """
            ## Example
            Use `value`.

            ```kotlin
            val value = 42
            println(value)
            ```
            """.trimIndent(),
        )

        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertTrue(blocks[1] is MarkdownBlock.Paragraph)
        val code = blocks.filterIsInstance<MarkdownBlock.Code>().single()
        assertEquals("kotlin", code.language)
        assertEquals("val value = 42\nprintln(value)", code.text)
    }
}

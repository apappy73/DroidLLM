package com.droidllm.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrOutputTest {

    @Test
    fun `block headers are stripped to one line each`() {
        val raw = "<PAGE><BLOCK>title[115, 75, 900, 140]<FORK>Safety warnings\n" +
            "<BLOCK>text[80, 200, 900, 400]<FORK>Read all instructions before use."

        assertEquals("Safety warnings\nRead all instructions before use.", OcrOutput.toPlainText(raw))
    }

    @Test
    fun `plain prose is passed through`() {
        assertEquals("just some text", OcrOutput.toPlainText("<PAGE>just some text"))
    }

    @Test
    fun `blank blocks are dropped`() {
        val raw = "<BLOCK>text[0, 0, 1, 1]<FORK>   \n<BLOCK>text[0, 0, 1, 1]<FORK>hello"

        assertEquals("hello", OcrOutput.toPlainText(raw))
    }
}

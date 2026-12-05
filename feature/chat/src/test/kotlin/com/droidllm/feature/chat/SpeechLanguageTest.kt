package com.droidllm.feature.chat

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeechLanguageTest {

    private val voices = listOf(Locale.ITALIAN, Locale.ENGLISH, Locale.FRENCH, Locale.GERMAN)

    @Test
    fun `detects a Latin language by its common words`() {
        val text = "The answer is this and that, but you should have the file in the folder."

        assertEquals(Locale.ENGLISH, spokenLanguage(text, voices))
    }

    @Test
    fun `detects Italian over the device locale`() {
        val text = "Il file non è stato trovato, ma puoi anche provare a cercarlo di nuovo."

        assertEquals(Locale.ITALIAN, spokenLanguage(text, voices))
    }

    @Test
    fun `a short unambiguous phrase is enough`() {
        assertEquals(Locale.FRENCH, spokenLanguage("Merci pour l'aide", voices))
    }

    @Test
    fun `detects a non-Latin script`() {
        assertEquals(Locale.forLanguageTag("ru"), spokenLanguage("Привет, как дела?", voices + Locale.forLanguageTag("ru")))
    }

    @Test
    fun `kana makes Japanese win over Han`() {
        val candidates = voices + Locale.JAPANESE + Locale.CHINESE
        assertEquals(Locale.JAPANESE, spokenLanguage("これはテストです", candidates))
        assertEquals(Locale.CHINESE, spokenLanguage("这是一个测试", candidates))
    }

    @Test
    fun `a Latin answer quoting a few foreign words stays Latin`() {
        val text = "You can write 北京 in the field and it will still be read in English."

        assertEquals(Locale.ENGLISH, spokenLanguage(text, voices))
    }

    @Test
    fun `ambiguous or unknown text yields no language`() {
        assertNull(spokenLanguage("ok", voices))
        assertNull(spokenLanguage("", voices))
        assertNull(spokenLanguage("The answer is this.", emptyList()))
    }

    @Test
    fun `a detected script with no installed voice is not returned`() {
        assertNull(spokenLanguage("Привет, как дела?", voices))
    }
}

package com.droidllm.feature.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * Reads assistant replies aloud through the platform text-to-speech engine
 * (`docs/08-improvement-plan.md` §4.1 C1).
 *
 * Kept deliberately low-footprint: nothing is bundled, the engine is only constructed the first
 * time something is spoken, it is steered towards an on-device voice so speech needs no network,
 * and it is shut down with the screen that owns it. Text is prepared so only the answer is spoken —
 * model reasoning (`<think>`) and markdown scaffolding are stripped — then split into sentences and
 * enqueued, so speech starts before the whole reply is ready and a new request flushes the old one.
 */
internal class SpeechController(context: Context) {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private var engine: TextToSpeech? = null
    private var initialising = false
    private var unavailable = false
    private var pendingAction: ((TextToSpeech) -> Unit)? = null
    private var finishCallback: (() -> Unit)? = null

    /** The final sentence of a request carries this id, so its `onDone` marks the request finished. */
    private val endUtteranceId = "droidllm-speech-end"

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) = completeIfLast(utteranceId)

        override fun onError(utteranceId: String?) = completeIfLast(utteranceId)
    }

    /**
     * Speaks [text]. [onFinished] runs once the last sentence has been read — or at once when there
     * is nothing speakable (empty answer, or no engine installed on the device).
     */
    fun speak(text: String, onFinished: () -> Unit) {
        val sentences = spokenSentences(text)
        if (sentences.isEmpty()) {
            onFinished()
            return
        }
        finishCallback = onFinished
        withEngine { engine ->
            // A new request supersedes anything still queued.
            engine.stop()
            // A reply can be in any language; steer the engine to it rather than the device locale.
            applyLanguage(engine, sentences.joinToString(" "))
            sentences.forEachIndexed { index, sentence ->
                val id = if (index == sentences.lastIndex) endUtteranceId else "droidllm-speech-$index"
                engine.speak(sentence, TextToSpeech.QUEUE_ADD, null, id)
            }
        }
    }

    /** Silences the engine and drops its queue. */
    fun stop() {
        pendingAction = null
        finishCallback = null
        engine?.stop()
    }

    /** Releases the engine; call when the owner is disposed so no speech service stays bound. */
    fun shutdown() {
        stop()
        engine?.shutdown()
        engine = null
        initialising = false
    }

    private fun completeIfLast(utteranceId: String?) {
        if (utteranceId != endUtteranceId) return
        finishNow()
    }

    private fun finishNow() {
        val callback = finishCallback ?: return
        finishCallback = null
        main.post { callback() }
    }

    /**
     * Runs [action] against the engine, creating and configuring it first if that has not happened
     * yet. A device with no working engine marks itself unavailable and the pending request finishes
     * immediately, so an unsupported device is a clean no-op.
     */
    private fun withEngine(action: (TextToSpeech) -> Unit) {
        if (unavailable) {
            finishNow()
            return
        }
        val current = engine
        if (current != null && !initialising) {
            action(current)
            return
        }
        pendingAction = action
        if (current == null && !initialising) {
            initialising = true
            engine = TextToSpeech(appContext) { status ->
                initialising = false
                if (status != TextToSpeech.SUCCESS) {
                    unavailable = true
                    engine = null
                    pendingAction = null
                    finishNow()
                    return@TextToSpeech
                }
                engine?.let(::configure)
                val queued = pendingAction
                pendingAction = null
                queued?.let { run -> engine?.let(run) }
            }
        }
    }

    private fun configure(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(listener)
    }

    /**
     * Points the engine at the language [text] is written in, so an English answer is not read with,
     * say, an Italian accent. The device locale is used when the language cannot be told or no voice
     * for it is installed. An unsupported language is not fatal: the engine keeps its default and
     * still speaks.
     */
    private fun applyLanguage(engine: TextToSpeech, text: String) {
        val installed = installedVoices(engine)
        val locale = spokenLanguage(text, installed.map { it.locale }) ?: Locale.getDefault()
        engine.setLanguage(locale)
        voiceFor(installed, locale)?.let { engine.voice = it }
    }

    /** Installed, on-device voices, so speech needs no network and no data plan. */
    private fun installedVoices(engine: TextToSpeech): List<Voice> =
        engine.voices.orEmpty().filter { voice ->
            !voice.isNetworkConnectionRequired &&
                !voice.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }

    /**
     * The best installed voice for [locale]: an exact match, then any voice in the same language,
     * then null so the engine keeps its default voice.
     */
    private fun voiceFor(voices: List<Voice>, locale: Locale): Voice? =
        voices.firstOrNull { it.locale == locale }
            ?: voices.firstOrNull { it.locale.language == locale.language }
}

/** Inline markdown punctuation that should not be pronounced. */
private val inlineMarkers = Regex("[*`#]")

/** Sentence and line breaks the answer is split on, so each chunk can start playing promptly. */
private val sentenceBoundary = Regex("(?<=[.!?。！？])\\s+|\\n+")

/**
 * The answer to [raw] as speakable sentences: reasoning and markdown code are dropped, block
 * structure is flattened, and the text is split so it can be enqueued a sentence at a time.
 */
internal fun spokenSentences(raw: String): List<String> {
    val answer = splitAssistantText(raw).answer
    if (answer.isBlank()) return emptyList()
    val flattened = parseMarkdown(answer).joinToString("\n") { block ->
        when (block) {
            // Code is never read character-by-character; it is skipped rather than garbled.
            is MarkdownBlock.Code -> ""
            is MarkdownBlock.Heading -> block.text
            is MarkdownBlock.ListItem -> block.text
            is MarkdownBlock.Quote -> block.text
            is MarkdownBlock.Paragraph -> block.text
        }
    }
    return flattened
        .replace(inlineMarkers, "")
        .split(sentenceBoundary)
        .map(String::trim)
        .filter(String::isNotEmpty)
}

/**
 * The language [text] is most likely written in, chosen from [candidates] — the locales of the
 * installed on-device voices. Non-Latin scripts are recognised by their Unicode range; Latin
 * languages are scored by how many common function words they contain. Returns null when the text is
 * too short or too evenly split to tell, so the caller can fall back to the device locale.
 */
internal fun spokenLanguage(text: String, candidates: List<Locale>): Locale? {
    val available = candidates.mapTo(mutableSetOf()) { it.language }
    if (available.isEmpty()) return null
    val script = scriptLanguage(text)?.takeIf(available::contains)
    if (script != null) return candidates.first { it.language == script }
    return latinLanguage(text, candidates)
}

/**
 * The language implied by a dominant non-Latin script in [text], or null when the text is mostly
 * Latin. A script only wins when it accounts for at least half of the letters, so a Latin answer
 * quoting a few foreign words is still treated as Latin.
 */
private fun scriptLanguage(text: String): String? {
    var latin = 0
    var cyrillic = 0
    var han = 0
    var kana = 0
    var hangul = 0
    var arabic = 0
    var greek = 0
    var hebrew = 0
    var devanagari = 0
    var thai = 0
    for (character in text) {
        if (!character.isLetter()) continue
        when (character.code) {
            in 0x0400..0x04FF -> cyrillic++
            in 0x4E00..0x9FFF -> han++
            in 0x3040..0x30FF -> kana++
            in 0xAC00..0xD7AF -> hangul++
            in 0x0600..0x06FF -> arabic++
            in 0x0370..0x03FF -> greek++
            in 0x0590..0x05FF -> hebrew++
            in 0x0900..0x097F -> devanagari++
            in 0x0E00..0x0E7F -> thai++
            else -> latin++
        }
    }
    val letters = latin + cyrillic + han + kana + hangul + arabic + greek + hebrew + devanagari + thai
    if (letters == 0) return null
    // Han and kana share one bucket: kana anywhere means Japanese, otherwise Han means Chinese.
    val cjk = han + kana
    val scripts = listOf(
        "ru" to cyrillic,
        "cjk" to cjk,
        "ko" to hangul,
        "ar" to arabic,
        "el" to greek,
        "he" to hebrew,
        "hi" to devanagari,
        "th" to thai,
    )
    val dominant = scripts.maxByOrNull { it.second } ?: return null
    if (dominant.second * 2 < letters) return null
    return if (dominant.first == "cjk") (if (kana > 0) "ja" else "zh") else dominant.first
}

/** Distinctive high-frequency function words per Latin language, a cheap signal of the language. */
private val latinMarkers: Map<String, Set<String>> = mapOf(
    "en" to setOf("the", "and", "is", "of", "to", "in", "that", "it", "you", "this", "for", "are", "with", "not", "have"),
    "it" to setOf("il", "la", "di", "che", "per", "non", "con", "una", "un", "sono", "gli", "del", "anche", "come", "più"),
    "es" to setOf("los", "las", "el", "que", "es", "por", "con", "para", "una", "como", "más", "pero", "este", "sin"),
    "fr" to setOf("les", "des", "et", "est", "une", "que", "pour", "dans", "pas", "vous", "avec", "plus", "sur", "nous"),
    "de" to setOf("der", "die", "das", "und", "ist", "ein", "eine", "nicht", "mit", "sich", "auf", "den", "dem", "auch"),
    "pt" to setOf("do", "da", "os", "as", "que", "não", "uma", "em", "para", "com", "como", "mais", "por", "seu", "você"),
    "nl" to setOf("het", "een", "van", "dat", "niet", "met", "voor", "zijn", "maar", "ook", "als", "dan", "wij", "deze"),
)

/**
 * The best-matching Latin language in [candidates] by how many [latinMarkers] it hits, or null when
 * the signal is too weak to be worth overriding the device locale.
 */
private fun latinLanguage(text: String, candidates: List<Locale>): Locale? {
    val words = text.lowercase().split(Regex("[^\\p{L}']+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return null
    val required = if (words.size <= 3) 1 else 2
    var winner: String? = null
    var bestScore = 0
    for (candidate in candidates) {
        val markers = latinMarkers[candidate.language] ?: continue
        val score = words.count(markers::contains)
        if (score > bestScore) {
            bestScore = score
            winner = candidate.language
        }
    }
    if (winner == null || bestScore < required) return null
    return candidates.first { it.language == winner }
}

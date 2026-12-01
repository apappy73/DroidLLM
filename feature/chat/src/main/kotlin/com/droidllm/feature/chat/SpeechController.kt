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
        // An unsupported language is not fatal: the engine keeps its default and still speaks.
        engine.setLanguage(Locale.getDefault())
        offlineVoice(engine, Locale.getDefault())?.let { engine.voice = it }
    }

    /**
     * An installed, on-device voice for [locale], so speech needs no network and no data plan. Falls
     * back to any installed voice in the same language, then to the engine's default voice.
     */
    private fun offlineVoice(engine: TextToSpeech, locale: Locale): Voice? {
        val voices = engine.voices ?: return null
        val installed = voices.filter { voice ->
            !voice.isNetworkConnectionRequired &&
                !voice.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        }
        return installed.firstOrNull { it.locale == locale }
            ?: installed.firstOrNull { it.locale.language == locale.language }
    }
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

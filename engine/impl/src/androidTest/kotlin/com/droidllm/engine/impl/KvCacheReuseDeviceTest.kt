package com.droidllm.engine.impl

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelFiles
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import java.io.File
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device spike for A1 — KV-cache reuse (`docs/08-improvement-plan.md` §2 A1).
 *
 * Runs the same conversation turn by turn twice and checks reuse is both faster and bit-identical to
 * a from-scratch prefill:
 *
 *  * **baseline** — a fresh session every turn, so the whole conversation is re-prefilled. This is the
 *    pre-A1 cost and its time-to-first-token grows with the conversation.
 *  * **reuse** — one long-lived session that keeps its KV cache, so each turn should decode only the
 *    new suffix and its TTFT should stay flat.
 *
 * Sampling is greedy (`temperature = 0`) with no repeat penalty, so a correct KV is what makes the two
 * passes produce identical tokens; any divergence fails the turn it happens on.
 *
 * No model is bundled. Stage `Ternary-Bonsai-2-4B-PQ2_0.gguf` into the test app's
 * `Android/data/<pkg>/files/models/` directory first (the test logs every path it tried), otherwise it
 * skips via [assumeTrue].
 */
@RunWith(AndroidJUnit4::class)
class KvCacheReuseDeviceTest {

    private val engine = TextEngine(PassThroughModelFileLocator)

    @Test
    fun reuseLowersTtftAndKeepsOutputIdentical() = runBlocking {
        val path = resolveModel()
        assumeTrue("no model staged (see class doc); tried ${modelCandidates()}", path != null)
        Log.i(TAG, "model: $path")

        val plan = EnginePlan.Text(
            lm = ModelFiles(
                listOf(
                    ModelFile(
                        role = FileRole.MAIN,
                        fileName = File(path!!).name,
                        localPath = path,
                        sizeBytes = File(path).length(),
                    ),
                ),
            ),
            contextLength = CONTEXT_TOKENS,
            chatTemplate = null,
        )
        val loadParams = LoadParams(contextLength = CONTEXT_TOKENS)

        // ---- pass 1: baseline, a fresh session per turn (full re-prefill) ----------------------------
        val baselineConversation = mutableListOf<ChatTurn>()
        val baselineText = ArrayList<String>(TURNS)
        val baselineTtft = ArrayList<Long>(TURNS)
        repeat(TURNS) { turn ->
            baselineConversation += userTurn(turn)
            val loaded = engine.load(plan, loadParams)
            val (text, ttftMs) = generateOnce(loaded.session, baselineConversation)
            engine.unload(loaded.session)
            baselineText += text
            baselineTtft += ttftMs
            baselineConversation += ChatTurn(MessageRole.ASSISTANT, text)
        }

        // ---- pass 2: reuse, one session for the whole conversation -----------------------------------
        val reuseConversation = mutableListOf<ChatTurn>()
        val reuseTtft = ArrayList<Long>(TURNS)
        val reused = engine.load(plan, loadParams)
        try {
            repeat(TURNS) { turn ->
                reuseConversation += userTurn(turn)
                val (text, ttftMs) = generateOnce(reused.session, reuseConversation)
                assertEquals("turn ${turn + 1}: reused output differs from a full prefill", baselineText[turn], text)
                reuseTtft += ttftMs
                // Reuse the baseline reply verbatim, so both passes prompt with the identical transcript.
                reuseConversation += ChatTurn(MessageRole.ASSISTANT, baselineText[turn])
            }
        } finally {
            engine.unload(reused.session)
        }

        Log.i(TAG, "baseline TTFT ms: $baselineTtft")
        Log.i(TAG, "reuse    TTFT ms: $reuseTtft")

        // The conversation only grows, so re-prefilling it must get steadily more expensive...
        assertTrue(
            "baseline prefill should grow: turn 1 ${baselineTtft.first()} ms -> " +
                "turn $TURNS ${baselineTtft.last()} ms",
            baselineTtft.last() > baselineTtft.first(),
        )
        // ...while reuse keeps TTFT flat: the last turn should cost far less than its full prefill.
        assertTrue(
            "reuse should stay flat: reuse $TURNS ${reuseTtft.last()} ms vs " +
                "baseline $TURNS ${baselineTtft.last()} ms",
            reuseTtft.last() * 2 < baselineTtft.last(),
        )
    }

    /** Runs one turn and returns its text plus the wall-clock milliseconds to the first token. */
    private suspend fun generateOnce(session: Session, turns: List<ChatTurn>): Pair<String, Long> {
        val start = System.nanoTime()
        var firstTokenAt = 0L
        val text = StringBuilder()
        engine.generate(session, Prompt(turns = turns.toList()), SAMPLING)
            .filter { it !is GenerateEvent.Progress }
            // Started + up to MAX_NEW_TOKENS tokens + a trailing Stats; `take` cancels the decode the
            // supported way if the model ignores the "one word" instruction (`streamGeneration` maps
            // that cancellation onto the native cancel flag).
            .take(MAX_NEW_TOKENS + 3)
            .collect { event ->
                when (event) {
                    is GenerateEvent.Token -> {
                        if (firstTokenAt == 0L) firstTokenAt = System.nanoTime()
                        text.append(event.text)
                    }
                    is GenerateEvent.Failed -> throw AssertionError("generation failed: ${event.error}")
                    else -> Unit
                }
            }
        val ttftMs = if (firstTokenAt == 0L) 0L else (firstTokenAt - start) / 1_000_000
        return text.toString() to ttftMs
    }

    private fun userTurn(turn: Int): ChatTurn = ChatTurn(
        role = MessageRole.USER,
        // Padding the prompt makes prefill — not decode — dominate TTFT, which is what A1 improves.
        text = "Filler sentence number $turn about nothing in particular, written to lengthen the " +
            "prompt so prefill cost is easy to see. Now reply with exactly one word.",
    )

    private fun resolveModel(): String? = modelCandidates().firstOrNull { File(it).canRead() }

    private fun modelCandidates(): List<String> = buildList {
        InstrumentationRegistry.getInstrumentation().context
            .getExternalFilesDir("models")
            ?.let { add(File(it, MODEL_NAME).absolutePath) }
        add("/sdcard/Android/data/com.droidllm.engine.impl.test/files/models/$MODEL_NAME")
        add("/data/local/tmp/droidllm/models/$MODEL_NAME")
    }

    private companion object {
        const val TAG = "KvCacheReuseSpike"
        const val TURNS = 15
        const val CONTEXT_TOKENS = 2048
        const val MAX_NEW_TOKENS = 24
        const val MODEL_NAME = "Ternary-Bonsai-2-4B-PQ2_0.gguf"

        val SAMPLING = SamplingParams(
            temperature = 0f,
            topK = 1,
            topP = 1f,
            minP = 0f,
            repeatPenalty = 1f,
            repeatLastN = 0,
            presencePenalty = 0f,
            seed = 1234L,
            stop = listOf("\n"),
        )
    }
}

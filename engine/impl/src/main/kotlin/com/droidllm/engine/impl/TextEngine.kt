package com.droidllm.engine.impl

import com.droidllm.core.model.EnginePlan
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.LoadedModel
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import com.droidllm.engine.api.StopReason
import com.droidllm.engine.api.wireName
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How often a live decode-rate sample is taken while tokens stream (`docs/08-improvement-plan.md`
 * §2 A2): often enough for the header to feel live, rarely enough not to flood the event channel.
 */
private const val PROGRESS_INTERVAL_NANOS = 250_000_000L

/**
 * The text runtime (`docs/04-engine-api.md` §2): standard text decode over the PrismML fork, native
 * code reached only through [NativeEngine].
 *
 * Threading (`docs/04-engine-api.md` §7): every native call — load, generate, free — is serialized
 * on a single decode thread, so one session is never used concurrently and a decode can only run
 * against a model that is still loaded. Token delivery marshals to the collector's dispatcher.
 */
class TextEngine internal constructor(
    private val native: NativeEngine,
    private val locator: ModelFileLocator = PassThroughModelFileLocator,
) : InferenceEngine {

    /** Production engine over the pinned native build. */
    constructor(locator: ModelFileLocator) : this(NativeBridge, locator)

    // One thread for all native work: llama.cpp contexts are not safe to use concurrently, and the
    // contract serializes load/generate/unload per session anyway.
    private val decodeDispatcher: CoroutineDispatcher =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "droidllm-decode").apply { isDaemon = true }
        }.asCoroutineDispatcher()

    override suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel {
        // TextEngine runs the LM only; a vision plan's projector is VisionEngine's concern, so a
        // text session over a vision plan simply ignores it (isProjectorLoaded stays false).
        val (files, chatTemplate) = when (plan) {
            is EnginePlan.Text -> plan.lm to plan.chatTemplate
            is EnginePlan.Vision -> plan.lm to plan.chatTemplate
            is EnginePlan.Unsupported ->
                error("load() called with an unsupported plan (${plan.error.code})")
        }

        // The stored locations are content URIs, whose files the app's uid cannot open; the locator
        // opens them so the native loader can read from the descriptors (docs/00-architecture.md §3).
        val opened = locator.resolve(files.paths)
        val (handle, supportsThinking) = try {
            withContext(decodeDispatcher) {
                val loaded = native.loadModel(
                    paths = opened.paths,
                    descriptors = opened.descriptors,
                    contextLength = params.contextLength,
                    nThreads = params.nThreads ?: 0,
                    nThreadsBatch = params.nThreads ?: 0,
                    nGpuLayers = params.nGpuLayers ?: 0,
                    kvTypeK = params.kvTypeK.nativeCode(),
                    kvTypeV = params.kvTypeV.nativeCode(),
                )
                // The template check is a native call too, so it stays on the decode thread (§7) and
                // is primed before the session is handed out (docs/08-improvement-plan.md §5 D2).
                loaded to if (isLoadFailure(loaded)) {
                    false
                } else {
                    native.supportsThinking(loaded, chatTemplate)
                }
            }
        } catch (failure: Throwable) {
            opened.close()
            throw failure
        }
        if (isLoadFailure(handle)) {
            opened.close()
            throw EngineException(loadErrorFor(native, handle))
        }
        return LoadedModel(
            TextSession(native, handle, chatTemplate, supportsThinking, opened),
            plan,
        )
    }

    override fun generate(
        session: Session,
        input: Prompt,
        params: SamplingParams,
    ): Flow<GenerateEvent> {
        val textSession = session as? TextSession
            ?: throw IllegalArgumentException(
                "generate() needs a Session returned by TextEngine.load()",
            )

        // Images are VisionEngine's concern; the text engine renders the conversation text only.
        val roles = Array(input.turns.size) { input.turns[it].role.wireName() }
        val contents = Array(input.turns.size) { input.turns[it].text }

        return streamGeneration(native, decodeDispatcher, textSession::handleOrNull, params.stop) {
                handle, sink ->
            native.generate(
                handle = handle,
                system = input.system,
                roles = roles,
                contents = contents,
                chatTemplate = textSession.chatTemplate,
                enableThinking = params.enableThinking.thinkingNativeCode(),
                // No cap from here: generation ends on EOS, a stop string, the caller's cancel,
                // or the context window filling up.
                maxTokens = -1,
                temperature = params.temperature,
                topK = params.topK,
                topP = params.topP,
                minP = params.minP,
                repeatPenalty = params.repeatPenalty,
                repeatLastN = params.repeatLastN,
                presencePenalty = params.presencePenalty,
                seed = params.seed ?: -1L,
                sink = sink,
            )
        }
    }

    override suspend fun unloadProjector(session: Session) {
        // A text session has no projector; VisionEngine frees one here.
    }

    override suspend fun unload(session: Session) {
        val textSession = session as? TextSession ?: return
        val handle = textSession.clear()
        if (handle != 0L) {
            withContext(decodeDispatcher) { native.freeModel(handle) }
        }
        textSession.closeFiles()
    }
}

/**
 * Drives one native prompt/response cycle and turns it into a [GenerateEvent] stream
 * (`docs/04-engine-api.md` §4): token stitching, stop-string buffering, live progress, stats and the
 * result-code mapping. Shared by [TextEngine] and [VisionEngine], which differ only in the native
 * call they pass as [run].
 *
 * @param handle reads the live native handle when collection starts; `0` means the model was
 *   unloaded and the stream fails instead of decoding.
 * @param run the native call to drive, given the live handle and the sink to stream into.
 */
internal fun streamGeneration(
    native: NativeEngine,
    decodeDispatcher: CoroutineDispatcher,
    handle: () -> Long,
    stop: List<String>,
    run: (handle: Long, sink: TokenSink) -> Int,
): Flow<GenerateEvent> = flow {
    val liveHandle = handle()
    if (liveHandle == 0L) {
        emit(GenerateEvent.Failed(EngineError.Unknown("the model has been unloaded")))
        return@flow
    }

    // Prefill can take seconds before the first token is produced, so the caller is told a run has
    // begun straight away rather than waiting on output (`docs/08-improvement-plan.md` §2 A2). The
    // decode call has not started yet, so reading the engine's prompt count here stays in order.
    emit(GenerateEvent.Started(native.promptTokens(liveHandle)))

    val generatedTokens = AtomicInteger(0)
    val lastTokenId = AtomicInteger(-1)
    val stitcher = Utf8Stitcher()
    val stopBuffer = StopBuffer(stop.filter(String::isNotEmpty))
    val startedAtNanos = System.nanoTime()

    coroutineScope {
        // The native loop pushes pieces back through a JNI callback, which cannot suspend, so the
        // sink hands each piece to this scope through an unbounded channel and the decode call runs
        // alongside on the single decode thread.
        val events = Channel<GenerateEvent>(Channel.UNLIMITED)
        val completion = CompletableDeferred<Int>()
        // The window the live decode rate is measured over; touched only from the decode thread.
        var rateWindowStartNanos = 0L
        var rateWindowStartCount = 0

        val sink = object : TokenSink {
            override fun onToken(bytes: ByteArray, tokenId: Int): Boolean {
                val count = generatedTokens.incrementAndGet()
                val text = stitcher.accept(bytes)
                if (text.isNotEmpty()) {
                    val emit = stopBuffer.accept(text)
                    if (emit.isNotEmpty()) {
                        lastTokenId.set(tokenId)
                        events.trySend(GenerateEvent.Token(emit, tokenId))
                    }
                }

                // A live rate, sampled at most every [PROGRESS_INTERVAL_NANOS] so the channel is not
                // flooded (`docs/08-improvement-plan.md` §2 A2). The window opens on the first token,
                // so prefill time is not counted against decode throughput; both fields are only ever
                // touched from this, the single decode thread (`docs/04-engine-api.md` §7).
                val now = System.nanoTime()
                if (rateWindowStartNanos == 0L) {
                    rateWindowStartNanos = now
                    rateWindowStartCount = count
                } else {
                    val windowNanos = now - rateWindowStartNanos
                    if (windowNanos >= PROGRESS_INTERVAL_NANOS) {
                        val decoded = count - rateWindowStartCount
                        events.trySend(
                            GenerateEvent.Progress(count, decoded / (windowNanos / 1e9)),
                        )
                        rateWindowStartNanos = now
                        rateWindowStartCount = count
                    }
                }
                // false stops the decode loop once a stop string has been seen.
                return !stopBuffer.stopped
            }
        }

        val producer = launch(decodeDispatcher) {
            try {
                completion.complete(run(liveHandle, sink))
            } catch (error: Throwable) {
                completion.completeExceptionally(error)
            } finally {
                events.close()
            }
        }

        try {
            events.consumeEach { emit(it) }
        } catch (cancellation: CancellationException) {
            // A JNI call cannot be interrupted, so stop the native loop by flag; the coroutineScope
            // below then waits for the blocked call to return.
            native.cancel(liveHandle)
            throw cancellation
        } finally {
            producer.cancel()
        }

        val tail = stopBuffer.flush()
        if (tail.isNotEmpty()) {
            emit(GenerateEvent.Token(tail, lastTokenId.get()))
        }

        val result = try {
            completion.await()
        } catch (error: Throwable) {
            emit(GenerateEvent.Failed(EngineError.Unknown(error.message ?: error.toString())))
            return@coroutineScope
        }

        if (result < 0) {
            emit(GenerateEvent.Failed(errorForResult(native, result)))
            return@coroutineScope
        }

        val elapsedSeconds = (System.nanoTime() - startedAtNanos) / 1_000_000_000.0
        val count = generatedTokens.get()
        emit(
            GenerateEvent.Stats(
                promptTokens = native.promptTokens(liveHandle),
                generatedTokens = count,
                tokensPerSec = if (elapsedSeconds > 0.0) count / elapsedSeconds else 0.0,
            ),
        )
        emit(GenerateEvent.Finished(reasonFor(result, stopBuffer.stopped)))
    }
}

/** Maps a [NativeEngine.loadModel] handle to the failure it stands for. */
internal fun loadErrorFor(native: NativeEngine, handle: Long): EngineError = when (handle) {
    LOAD_MODEL_NOT_FOUND -> EngineError.ModelNotFound
    LOAD_OUT_OF_MEMORY -> EngineError.OutOfMemory
    LOAD_UNSUPPORTED_QUANTIZATION -> EngineError.UnsupportedQuantization
    LOAD_FAILED_MODEL -> EngineError.LoadFailedModel
    else -> EngineError.Unknown(native.lastError() ?: "unknown native error")
}

/** Maps a `RESULT_*` decode failure to the engine's error vocabulary. */
internal fun errorForResult(native: NativeEngine, result: Int): EngineError = when (result) {
    RESULT_CONTEXT_OVERFLOW -> EngineError.ContextOverflow
    else -> EngineError.Unknown(native.lastError() ?: "unknown native error")
}

/** Maps a successful `RESULT_*` decode code to why generation stopped. */
internal fun reasonFor(result: Int, stopped: Boolean): StopReason = when {
    // A stop string ends the native loop with RESULT_CANCELLED, so check it first.
    stopped -> StopReason.STOP_SEQUENCE
    result == RESULT_MAX_TOKENS -> StopReason.MAX_TOKENS
    result == RESULT_CANCELLED -> StopReason.CANCELLED
    else -> StopReason.END_OF_TEXT
}

/**
 * An opaque handle to one loaded model (`docs/04-engine-api.md` §1). All state lives in the native
 * session; [handle] is the opaque pointer to it, zero once [TextEngine.unload] has freed it.
 */
internal class TextSession(
    private val native: NativeEngine,
    handle: Long,
    val chatTemplate: String?,
    override val supportsThinking: Boolean,
    private val files: ResolvedFiles,
) : Session {

    private val handle = AtomicLong(handle)

    override val isProjectorLoaded: Boolean = false

    /** The live native handle, or `0` once unloaded. */
    fun handleOrNull(): Long = handle.get()

    /** Takes the handle, leaving `0` behind so it is freed exactly once. */
    fun clear(): Long = handle.getAndSet(0L)

    /** Releases the descriptors backing the model once the native model has been freed. */
    fun closeFiles() = files.close()

    override fun cancel() {
        val current = handle.get()
        if (current != 0L) {
            native.cancel(current)
        }
    }
}

/**
 * Reassembles UTF-8 text from token pieces. A byte-fallback tokenizer can end a token mid-character,
 * so the trailing bytes of an incomplete sequence are held back and prepended to the next piece —
 * decoding each piece on its own would emit U+FFFD for every non-ASCII character.
 */
internal class Utf8Stitcher {

    private val carry = ByteArray(4)
    private var carried = 0

    fun accept(piece: ByteArray): String {
        val buffer = ByteArray(carried + piece.size)
        System.arraycopy(carry, 0, buffer, 0, carried)
        System.arraycopy(piece, 0, buffer, carried, piece.size)

        val keep = incompleteTailLength(buffer)
        val text = String(buffer, 0, buffer.size - keep, Charsets.UTF_8)
        System.arraycopy(buffer, buffer.size - keep, carry, 0, keep)
        carried = keep
        return text
    }

    /** Number of trailing bytes that do not yet form a complete UTF-8 sequence (0..3). */
    private fun incompleteTailLength(bytes: ByteArray): Int {
        for (back in 1..minOf(3, bytes.size)) {
            val byte = bytes[bytes.size - back].toInt() and 0xFF
            if (byte and 0xC0 != 0x80) {
                // A lead byte (or ASCII): how many bytes the character needs in total.
                val expected = when {
                    byte and 0x80 == 0 -> 1
                    byte and 0xE0 == 0xC0 -> 2
                    byte and 0xF0 == 0xE0 -> 3
                    byte and 0xF8 == 0xF0 -> 4
                    else -> return 0
                }
                return if (back < expected) back else 0
            }
        }
        return 0
    }
}

/**
 * Withholds the tail of generated text that could still be the beginning of a stop string, so a stop
 * sequence split across tokens is never shown, then reports [stopped] once one is seen
 * (`docs/04-engine-api.md` §4).
 */
internal class StopBuffer(private val stops: List<String>) {

    private val pending = StringBuilder()
    private val holdback = (stops.maxOfOrNull(String::length) ?: 0) - 1

    var stopped = false
        private set

    /** Appends [text] and returns the part that is now safe to show (possibly empty). */
    fun accept(text: String): String {
        if (stops.isEmpty()) return text
        if (stopped) return ""

        pending.append(text)
        val index = stops.map { pending.indexOf(it) }.filter { it >= 0 }.minOrNull()
        if (index != null) {
            stopped = true
            return pending.substring(0, index).also { pending.setLength(0) }
        }
        val safe = pending.length - holdback
        if (safe <= 0) return ""
        return pending.substring(0, safe).also { pending.delete(0, safe) }
    }

    /** Text still held back when generation ends for a reason other than a stop string. */
    fun flush(): String = pending.toString().also { pending.setLength(0) }
}

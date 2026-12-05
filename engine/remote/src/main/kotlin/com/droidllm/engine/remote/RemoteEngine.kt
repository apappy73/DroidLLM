package com.droidllm.engine.remote

import com.droidllm.core.model.EnginePlan
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.LoadedModel
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import com.droidllm.engine.api.StopReason
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource

/** How often a live decode-rate sample is taken, matching the native engine. */
private const val PROGRESS_INTERVAL_NANOS = 250_000_000L

/** Cap on how much of an error body is read, so a large HTML error page cannot balloon. */
private const val ERROR_BODY_LIMIT = 8_192L

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/**
 * The remote runtime (`docs/09-remote-providers.md` §5): a second [InferenceEngine] that streams an
 * OpenAI-compatible server's Server-Sent Events into the same `Flow<GenerateEvent>` the native
 * engine produces, so nothing downstream of `generate` changes.
 *
 * Remote "load" is a no-op (R4) — there is no GGUF to mmap and no memory to gate — so unlike
 * [com.droidllm.engine.impl.TextEngine] this engine never calls [load]; the chat backend opens a
 * [RemoteSession] directly through [open]. [load] is left as an explicit failure so a mistaken caller
 * is told why rather than silently handed a session that ignores its plan.
 *
 * @param http the shared client; its timeouts and interceptors are the caller's policy, as in
 *   `:data:sources`.
 */
class RemoteEngine(
    private val http: OkHttpClient,
) : InferenceEngine {

    /**
     * Opens a session for one provider model. Nothing is allocated and no request is sent yet; the
     * first [generate] is what talks to the server.
     *
     * @param baseUrl the OpenAI base, e.g. `https://api.openai.com/v1` (a trailing slash is allowed).
     * @param apiKey sent as `Authorization: Bearer …`; `null`/blank sends no header.
     * @param supportsThinking whether the model reasons in `<think>` tags, so the UI offers the
     *   Thinking toggle (`docs/09-remote-providers.md` §7).
     */
    fun open(
        baseUrl: String,
        modelId: String,
        apiKey: String? = null,
        supportsThinking: Boolean = false,
    ): RemoteSession = RemoteSession(baseUrl, modelId, apiKey, supportsThinking)

    /**
     * Not used by the remote path (R4). A remote model has no [EnginePlan]; the backend builds its
     * [RemoteSession] from the provider row instead, so a call here is a bug.
     */
    override suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel =
        throw UnsupportedOperationException(
            "RemoteEngine has no load; use open() to get a session (docs/09-remote-providers.md §2, R4)",
        )

    override fun generate(
        session: Session,
        input: Prompt,
        params: SamplingParams,
    ): Flow<GenerateEvent> {
        val remote = session as? RemoteSession
            ?: throw IllegalArgumentException(
                "generate() needs a RemoteSession from RemoteEngine.open()",
            )

        return flow {
            val request = try {
                requestFor(remote, input, params)
            } catch (invalid: IllegalArgumentException) {
                emit(GenerateEvent.Failed(EngineError.RemoteUnreachable))
                return@flow
            }

            val state = RunState(System.nanoTime())

            coroutineScope {
                // The blocking HTTP read runs on its own thread and hands events back through an
                // unbounded channel, exactly as the native loop does; the flow coroutine stays on
                // the collector's dispatcher and only re-emits (a `flow` cannot emit from a
                // different context).
                val events = Channel<GenerateEvent>(Channel.UNLIMITED)
                val producer = launch(Dispatchers.IO) {
                    drain(remote, request, params, state, events)
                }

                try {
                    events.consumeEach { emit(it) }
                } catch (cancellation: CancellationException) {
                    // The collector went away (a new generation started); abort the blocked read so
                    // the connection is not left open. The producer's own failure is discarded.
                    remote.cancel()
                    throw cancellation
                } finally {
                    producer.cancel()
                }
            }
        }
    }

    /** Remote sessions hold no projector. */
    override suspend fun unloadProjector(session: Session) {
        // No projector exists on this path.
    }

    /** Frees the session: nothing to release but any in-flight request. */
    override suspend fun unload(session: Session) {
        (session as? RemoteSession)?.cancel()
    }

    private fun requestFor(session: RemoteSession, input: Prompt, params: SamplingParams): Request {
        val body = OpenAiChatProtocol.requestBody(session.modelId, input, params)
        return Request.Builder()
            .url("${session.baseUrl.trimEnd('/')}/chat/completions")
            .header("Accept", "text/event-stream")
            .apply {
                session.apiKey?.takeIf(String::isNotBlank)?.let { header("Authorization", "Bearer $it") }
            }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /**
     * Runs on the IO dispatcher: sends the request, then turns the SSE body into events. Always
     * closes [events] so the collecting flow terminates.
     *
     * A provider can fail one request with a transient status and serve the next, so a first attempt
     * that comes back retryable is silently sent once more (§3.2); nothing has been emitted yet, so
     * the retry is invisible and cannot duplicate output. The run owns its calls, attaching each so
     * [RemoteSession.cancel] aborts the one in flight.
     */
    private fun drain(
        session: RemoteSession,
        request: Request,
        params: SamplingParams,
        state: RunState,
        events: SendChannel<GenerateEvent>,
    ) {
        var call: Call? = null
        try {
            var attempt = 0
            while (true) {
                val started = http.newCall(request)
                call = started
                session.attach(started)
                var retry = false
                started.execute().use { response ->
                    if (response.isSuccessful) {
                        val source = response.body?.source()
                        if (source == null) {
                            events.trySend(GenerateEvent.Failed(EngineError.RemoteBadResponse))
                            return
                        }
                        // The request is accepted, so work has begun; the exact prompt count only
                        // arrives with a usage chunk, hence 0 here (`docs/09-remote-providers.md` §3).
                        events.trySend(GenerateEvent.Started(promptTokens = 0))
                        val reason = pump(source, params, state, events)
                        events.trySend(GenerateEvent.Stats(state.promptTokens, state.outputTokens(), state.tokensPerSec()))
                        events.trySend(GenerateEvent.Finished(reason))
                        return
                    }
                    if (attempt == 0 && !session.cancelled && isTransientStatus(response.code)) {
                        retry = true
                    } else {
                        val detail = response.peekBody(ERROR_BODY_LIMIT).string()
                        events.trySend(GenerateEvent.Failed(errorForStatus(response.code, detail)))
                    }
                }
                if (!retry) return
                attempt++
            }
        } catch (failure: IOException) {
            if (session.cancelled) {
                // The user pressed stop: the call was cancelled under us, so this is a clean finish.
                events.trySend(GenerateEvent.Stats(state.promptTokens, state.outputTokens(), state.tokensPerSec()))
                events.trySend(GenerateEvent.Finished(StopReason.CANCELLED))
            } else {
                // DNS, TLS, timeout or a dropped connection all read as "couldn't reach it".
                events.trySend(GenerateEvent.Failed(EngineError.RemoteUnreachable))
            }
        } catch (cancelled: CancellationException) {
            // The producer was cancelled because the collector went away; there is no one to tell.
            throw cancelled
        } catch (unexpected: Throwable) {
            events.trySend(GenerateEvent.Failed(EngineError.RemoteBadResponse))
        } finally {
            call?.let(session::detach)
            events.close()
        }
    }

    /**
     * Reads the `data:` lines of the stream and translates them (`docs/09-remote-providers.md` §3):
     * content/reasoning deltas become [GenerateEvent.Token]s, inter-chunk timing becomes throttled
     * [GenerateEvent.Progress], and the terminal `finish_reason` becomes the [StopReason].
     */
    private fun pump(
        source: BufferedSource,
        params: SamplingParams,
        state: RunState,
        events: SendChannel<GenerateEvent>,
    ): StopReason {
        val reasoning = ReasoningNormalizer(events)
        var finishReason: String? = null
        var windowStartNanos = System.nanoTime()
        var windowStartCount = 0

        // A live rate, sampled at most every [PROGRESS_INTERVAL_NANOS] so the channel is not flooded.
        fun sample() {
            val now = System.nanoTime()
            val windowNanos = now - windowStartNanos
            if (windowNanos < PROGRESS_INTERVAL_NANOS) return
            val count = state.generated.get()
            val decoded = count - windowStartCount
            windowStartNanos = now
            windowStartCount = count
            val seconds = windowNanos / 1e9
            if (seconds > 0.0) {
                events.trySend(GenerateEvent.Progress(count, decoded / seconds))
            }
        }

        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith(OpenAiChatProtocol.DATA_PREFIX)) continue
            val payload = line.substring(OpenAiChatProtocol.DATA_PREFIX.length).trim()
            if (payload.isEmpty()) continue
            if (payload == OpenAiChatProtocol.DONE_MARKER) break

            val chunk = try {
                OpenAiChatProtocol.decodeChunk(payload)
            } catch (malformed: SerializationException) {
                events.trySend(GenerateEvent.Failed(EngineError.RemoteBadResponse))
                return StopReason.END_OF_TEXT
            } catch (malformed: IllegalArgumentException) {
                events.trySend(GenerateEvent.Failed(EngineError.RemoteBadResponse))
                return StopReason.END_OF_TEXT
            }

            if (chunk.error != null && chunk.error !is JsonNull) {
                events.trySend(GenerateEvent.Failed(EngineError.RemoteBadResponse))
                return StopReason.END_OF_TEXT
            }

            for (choice in chunk.choices) {
                val delta = choice.delta
                // A provider that reasons separately gets its stream wrapped in <think> tags so the
                // collapsible UI (splitAssistantText) works exactly as it does for local models (§3.1).
                val thought = delta.reasoningContent?.takeIf(String::isNotEmpty)
                    ?: delta.reasoning?.takeIf(String::isNotEmpty)
                if (thought != null) {
                    reasoning.emitThought(thought)
                    state.noteToken()
                    sample()
                }
                val text = delta.content
                if (!text.isNullOrEmpty()) {
                    reasoning.closeThought()
                    events.trySend(GenerateEvent.Token(text, OpenAiChatProtocol.NO_TOKEN_ID))
                    state.noteToken()
                    sample()
                }
                if (choice.finishReason != null) finishReason = choice.finishReason
            }

            chunk.usage?.let(state::applyUsage)
        }

        // A stream that ends without a content delta still needs its reasoning block closed.
        reasoning.closeThought()
        return stopReasonFor(finishReason, params.stop)
    }
}

/**
 * A remote generation session (`docs/09-remote-providers.md` §2): a handle to one provider model with
 * nothing loaded. [cancel] aborts the in-flight request so the stream finishes with
 * [StopReason.CANCELLED].
 */
class RemoteSession internal constructor(
    /** The provider's OpenAI base URL. */
    val baseUrl: String,
    /** The id sent as `model`. */
    val modelId: String,
    internal val apiKey: String?,
    override val supportsThinking: Boolean,
) : Session {

    private val callRef = AtomicReference<Call?>(null)
    private val cancelledFlag = AtomicBoolean(false)

    override val isProjectorLoaded: Boolean get() = false

    /** Whether [cancel] was called for the run in flight; read when the read fails. */
    internal val cancelled: Boolean get() = cancelledFlag.get()

    internal fun attach(call: Call) {
        // A session outlives a single run, so the cancellation flag is reset as each run starts.
        cancelledFlag.set(false)
        callRef.set(call)
        // If cancel() raced in before the call was stored, it missed it; re-check so the request
        // that just started is not left running.
        if (cancelledFlag.get()) call.cancel()
    }

    internal fun detach(call: Call) {
        callRef.compareAndSet(call, null)
    }

    override fun cancel() {
        cancelledFlag.set(true)
        callRef.get()?.cancel()
    }
}

/**
 * Tracks the figures the trailing [GenerateEvent.Stats] needs while the stream runs.
 *
 * @param referenceNanos when the run started, used as the rate's reference if no token ever arrives.
 */
private class RunState(private val referenceNanos: Long) {

    /** Content/reasoning pieces seen so far, used for [GenerateEvent.Progress]. */
    val generated = AtomicInteger(0)

    @Volatile
    var promptTokens = 0
        private set

    @Volatile
    private var usageGenerated = -1

    @Volatile
    private var firstTokenNanos = 0L

    fun noteToken() {
        generated.incrementAndGet()
        if (firstTokenNanos == 0L) firstTokenNanos = System.nanoTime()
    }

    fun applyUsage(usage: ChunkUsage) {
        promptTokens = usage.promptTokens
        if (usage.completionTokens > 0) usageGenerated = usage.completionTokens
    }

    /** The authoritative output count: the provider's usage when it sent one, else the piece count. */
    fun outputTokens(): Int = if (usageGenerated >= 0) usageGenerated else generated.get()

    /** Decode throughput over the window from the first token to now, in tokens per second. */
    fun tokensPerSec(): Double {
        val from = if (firstTokenNanos > 0L) firstTokenNanos else referenceNanos
        val seconds = (System.nanoTime() - from) / 1e9
        return if (seconds > 0.0) outputTokens() / seconds else 0.0
    }
}

/**
 * Normalizes a provider's separate reasoning field into the in-band `<think>…</think>` the rest of
 * the app already understands (`docs/09-remote-providers.md` §3.1). The opener is written on the
 * first reasoning piece and the closer on the first answer piece, or at the end of the stream.
 */
private class ReasoningNormalizer(private val events: SendChannel<GenerateEvent>) {

    private var open = false

    fun emitThought(text: String) {
        if (!open) {
            events.trySend(GenerateEvent.Token("<think>", OpenAiChatProtocol.NO_TOKEN_ID))
            open = true
        }
        events.trySend(GenerateEvent.Token(text, OpenAiChatProtocol.NO_TOKEN_ID))
    }

    fun closeThought() {
        if (!open) return
        events.trySend(GenerateEvent.Token("</think>", OpenAiChatProtocol.NO_TOKEN_ID))
        open = false
    }
}

/** Maps an HTTP status and its body's text to the §3.2 vocabulary, never surfacing the raw body. */
internal fun errorForStatus(code: Int, body: String): EngineError {
    val detail = body.lowercase()
    return when (code) {
        401, 403 -> EngineError.RemoteAuthFailed
        429 -> EngineError.RemoteRateLimited
        400 -> when {
            detail.containsAny("image", "vision", "modality", "multimodal") ->
                EngineError.RemoteUnsupportedInput
            detail.containsAny("context", "too long", "too many tokens", "maximum length") ->
                EngineError.RemoteContextOverflow
            else -> EngineError.RemoteBadResponse
        }
        else -> EngineError.RemoteBadResponse
    }
}

/**
 * Whether a status is worth one silent retry: a gateway 5xx, or a 408/425 that says "not now". A 429
 * is excluded on purpose — a rate limit needs a wait, and its own message already tells the user so.
 */
private fun isTransientStatus(code: Int): Boolean = code == 408 || code == 425 || code in 500..599

/** Maps the terminal `finish_reason` to why the stream stopped (`docs/09-remote-providers.md` §3). */
internal fun stopReasonFor(finishReason: String?, stop: List<String>): StopReason = when (finishReason) {
    "length" -> StopReason.MAX_TOKENS
    // The server reports "stop" both for its end-of-text and for a configured stop string; when the
    // caller sent stop strings the latter is the useful label.
    "stop" -> if (stop.any(String::isNotEmpty)) StopReason.STOP_SEQUENCE else StopReason.END_OF_TEXT
    else -> StopReason.END_OF_TEXT
}

private fun String.containsAny(vararg needles: String): Boolean = needles.any(::contains)

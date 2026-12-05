package com.droidllm.engine.remote

import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.wireName
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * The OpenAI **Chat Completions** wire dialect (`docs/09-remote-providers.md` §3): one shape covers
 * OpenAI, a LiteLLM gateway, Ollama, LM Studio and vLLM, so a single encoder/decoder pair is the
 * whole protocol surface.
 *
 * A remote provider never exposes token ids, so every token the decoder produces is tagged with
 * [NO_TOKEN_ID]; nothing downstream depends on the id.
 */
internal object OpenAiChatProtocol {

    /** The `tokenId` a remote stream reports — honest, because the server never sends one. */
    const val NO_TOKEN_ID = -1

    /** The `data:` prefix of one Server-Sent Events line. */
    const val DATA_PREFIX = "data:"

    /** The terminator OpenAI sends after the last chunk. */
    const val DONE_MARKER = "[DONE]"

    /**
     * `encodeDefaults = true` keeps `stream`/`include_usage` on the wire even though they sit at
     * their defaults, while `explicitNulls = false` drops the knobs the caller left unset (`stop`,
     * `seed`, …) instead of sending them as `null`.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** The `POST {baseUrl}/chat/completions` request body for one turn. */
    fun requestBody(modelId: String, input: Prompt, params: SamplingParams): String {
        val messages = buildList {
            input.system?.takeIf(String::isNotBlank)?.let {
                add(WireMessage(role = "system", content = JsonPrimitive(it)))
            }
            input.turns.forEach { add(messageFor(it)) }
        }

        val request = ChatCompletionRequest(
            model = modelId,
            messages = messages,
            stream = true,
            streamOptions = StreamOptions(includeUsage = true),
            temperature = params.temperature,
            topP = params.topP,
            stop = params.stop.filter(String::isNotEmpty).takeIf { it.isNotEmpty() },
            seed = params.seed,
            // llama.cpp's repeat_penalty has no exact OpenAI twin; the linear offset is the usual
            // approximation (1.0 → no penalty → 0.0), clamped to the API's accepted range.
            frequencyPenalty = params.repeatPenalty
                .takeIf { it != 1f }
                ?.minus(1f)
                ?.coerceIn(-2f, 2f),
            // LiteLLM/vLLM pass a chat-template kwarg straight through to the model's template, which
            // is the portable "thinking" knob; provider-native switches are a follow-on (§3).
            chatTemplateKwargs = params.enableThinking?.let { ChatTemplateKwargs(it) },
        )
        return json.encodeToString(ChatCompletionRequest.serializer(), request)
    }

    /** Decodes one `data:` payload into a stream chunk. */
    fun decodeChunk(payload: String): ChatCompletionChunk =
        json.decodeFromString(ChatCompletionChunk.serializer(), payload)

    private fun messageFor(turn: ChatTurn): WireMessage = WireMessage(
        role = turn.role.wireName(),
        content = if (turn.images.isEmpty()) JsonPrimitive(turn.text) else multimodal(turn),
    )

    /**
     * An image turn's `content` array (`docs/09-remote-providers.md` §3): a text part, then one
     * `image_url` part per image, sent unconditionally with no capability gate (R8).
     */
    private fun multimodal(turn: ChatTurn): JsonElement = buildJsonArray {
        if (turn.text.isNotBlank()) {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", turn.text)
                },
            )
        }
        turn.images.forEach { image ->
            add(
                buildJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", RemoteImages.dataUrl(image)) }
                },
            )
        }
    }
}

@Serializable
private data class ChatCompletionRequest(
    val model: String,
    val messages: List<WireMessage>,
    val stream: Boolean,
    @SerialName("stream_options") val streamOptions: StreamOptions,
    val temperature: Float,
    @SerialName("top_p") val topP: Float,
    val stop: List<String>? = null,
    val seed: Long? = null,
    @SerialName("frequency_penalty") val frequencyPenalty: Float? = null,
    @SerialName("chat_template_kwargs") val chatTemplateKwargs: ChatTemplateKwargs? = null,
)

@Serializable
private data class StreamOptions(
    @SerialName("include_usage") val includeUsage: Boolean,
)

@Serializable
private data class ChatTemplateKwargs(
    @SerialName("enable_thinking") val enableThinking: Boolean,
)

@Serializable
private data class WireMessage(
    val role: String,
    /** A plain string for a text turn, or a content-part array for a multimodal one. */
    val content: JsonElement,
)

/** One `data:` chunk of the completion stream. */
@Serializable
internal data class ChatCompletionChunk(
    val choices: List<ChunkChoice> = emptyList(),
    val usage: ChunkUsage? = null,
    /** Providers that fail mid-stream send an error object rather than a choice. */
    val error: JsonElement? = null,
)

@Serializable
internal data class ChunkChoice(
    val delta: ChunkDelta = ChunkDelta(),
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
internal data class ChunkDelta(
    val content: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    /** Some providers (OpenRouter and friends) name the reasoning field `reasoning`. */
    val reasoning: String? = null,
)

@Serializable
internal data class ChunkUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
)

package com.droidllm.core.model

import java.time.Instant

/**
 * A user-configured remote endpoint (`docs/09-remote-providers.md` §4). The API key is deliberately
 * **not** part of this type: it is held in Keystore-backed storage and looked up by [id] when a
 * request is made, so a secret never reaches the UI or the database.
 */
data class RemoteProvider(
    /** `0` before the row is written; the database assigns the id. */
    val id: Long = 0L,
    val displayName: String,
    /** The OpenAI-style base URL, e.g. `https://api.openai.com/v1`. */
    val baseUrl: String,
    val kind: RemoteProviderKind = RemoteProviderKind.OPENAI_COMPATIBLE,
    /** Whether an API key is stored for this provider; the secret itself is never readable here. */
    val hasKey: Boolean = false,
    val createdAt: Instant? = null,
    val updatedAt: Instant? = null,
)

/**
 * The wire dialect a provider speaks (`docs/09-remote-providers.md` §3). v1 speaks only the OpenAI
 * Chat Completions shape; the enum leaves room for a native dialect later.
 */
enum class RemoteProviderKind {
    OPENAI_COMPATIBLE,
}

/**
 * One model a provider advertises, cached from `GET {baseUrl}/models`
 * (`docs/09-remote-providers.md` §4). The list is a **cache**: it is refreshed on demand and never
 * treated as authoritative.
 */
data class RemoteProviderModel(
    val providerId: Long,
    /** The id sent back as `model` in a request, e.g. `gpt-4o-mini`. */
    val modelId: String,
    val displayName: String,
    /** Whether the model reasons in `<think>` tags; per-model, defaults to `false` (`docs/09` §3.1). */
    val supportsThinking: Boolean = false,
    /** The model's context window, or `null`; remote targets default to 64K (`docs/09` §4, R9). */
    val contextLength: Int? = null,
    val lastSeenAt: Instant? = null,
)

/**
 * A well-known, ready-to-add provider shown as a quick-pick in the Add flow
 * (`docs/09-remote-providers.md` §4.1, decision R12). It carries only public facts — a name and a
 * base URL — so no secret is involved until the user pastes a key.
 */
data class KnownProvider(
    val displayName: String,
    val baseUrl: String,
    val kind: RemoteProviderKind = RemoteProviderKind.OPENAI_COMPATIBLE,
)

/**
 * The built-in preset catalog of known OpenAI-compatible providers (`docs/09-remote-providers.md`
 * §4.1, decision R12). Cloud and aggregator services only: a self-hosted box (Ollama, LM Studio,
 * vLLM, a private LiteLLM gateway) is added through the "Custom" entry, not offered here.
 */
object KnownProviders {

    val ALL: List<KnownProvider> = listOf(
        KnownProvider("OpenAI", "https://api.openai.com/v1"),
        KnownProvider("Groq", "https://api.groq.com/openai/v1"),
        KnownProvider("Mistral AI", "https://api.mistral.ai/v1"),
        KnownProvider("Together AI", "https://api.together.xyz/v1"),
        KnownProvider("Fireworks AI", "https://api.fireworks.ai/inference/v1"),
        KnownProvider("xAI (Grok)", "https://api.x.ai/v1"),
        KnownProvider("Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"),
        KnownProvider("OpenRouter", "https://openrouter.ai/api/v1"),
        KnownProvider("DeepInfra", "https://api.deepinfra.com/v1/openai"),
    )
}

package com.droidllm.data.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Lists the models a remote provider advertises (`docs/09-remote-providers.md` §4, R6).
 *
 * One call, `GET {baseUrl}/models` with the OpenAI Chat Completions dialect — the same shape OpenAI,
 * LiteLLM, Ollama, LM Studio, vLLM and OpenRouter all serve. The result feeds the cached model list
 * ([com.droidllm.data.store.RemoteProviderRepository.replaceModels]); when a server does not
 * implement `/models` the Add flow lets the user type a model id instead.
 *
 * @param http the shared client — timeouts, caching and interceptors are the caller's policy.
 */
class RemoteModelsClient(private val http: OkHttpClient) {

    /**
     * The provider's model ids.
     *
     * @param baseUrl the provider's OpenAI base, e.g. `https://api.openai.com/v1`.
     * @param apiKey sent as `Authorization: Bearer …`; `null`/blank sends no header.
     * @throws IllegalArgumentException when [baseUrl] is not an absolute URL.
     * @throws SourceHttpException when the server answers a non-2xx status.
     */
    suspend fun listModels(baseUrl: String, apiKey: String? = null): List<String> =
        withContext(Dispatchers.IO) {
            val url = modelsUrl(baseUrl)
            val request = Request.Builder()
                .url(url)
                .apply { apiKey?.takeIf { it.isNotBlank() }?.let { header(AUTHORIZATION, "Bearer $it") } }
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw SourceHttpException(response.code, url.toString())
                json.decodeFromString<RemoteModelsResponseDto>(response.body?.string().orEmpty())
                    .data
                    .mapNotNull { it.id?.takeIf(String::isNotBlank) }
                    .distinct()
            }
        }

    private fun modelsUrl(baseUrl: String): HttpUrl =
        baseUrl.trim().trimEnd('/').toHttpUrl().newBuilder()
            .addPathSegment(MODELS)
            .build()

    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        const val MODELS = "models"
        const val AUTHORIZATION = "Authorization"
    }
}

@Serializable
private data class RemoteModelsResponseDto(val data: List<RemoteModelEntryDto> = emptyList())

@Serializable
private data class RemoteModelEntryDto(val id: String? = null)

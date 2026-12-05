package com.droidllm.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.droidllm.core.model.KnownProvider
import com.droidllm.core.model.RemoteProvider
import com.droidllm.core.model.RemoteProviderModel
import com.droidllm.data.sources.RemoteModelsClient
import com.droidllm.data.sources.SourceHttpException
import com.droidllm.data.store.RemoteProviderRepository
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The in-progress Add/Edit provider form (`docs/09-remote-providers.md` §6 flow 1). Held in the
 * view-model rather than the composable so a test connection or save that outlives a recomposition
 * keeps its state.
 */
data class ProviderEditorState(
    /** `null` while adding; the provider's id while editing. */
    val providerId: Long? = null,
    val displayName: String = "",
    val baseUrl: String = "",
    /** The key being typed. Blank on edit means "keep the stored key" (R7). */
    val apiKey: String = "",
    /** A key is already stored for this provider, so a blank field does not clear it. */
    val keyIsSet: Boolean = false,
    /** Whether the preset quick-pick (R12) is expanded. */
    val showPresets: Boolean = false,
    val busy: Boolean = false,
    val status: String? = null,
    val statusIsError: Boolean = false,
) {
    val isNew: Boolean get() = providerId == null
    val canSave: Boolean get() = displayName.isNotBlank() && baseUrl.isNotBlank() && !busy
}

/** The Providers destination's state (`docs/09-remote-providers.md` §5, R10). */
data class ProvidersUiState(
    val providers: List<RemoteProvider> = emptyList(),
    /** Each provider's cached model list, keyed by provider id. */
    val modelsByProvider: Map<Long, List<RemoteProviderModel>> = emptyMap(),
    /** The open Add/Edit form, or `null` when the list is showing. */
    val editor: ProviderEditorState? = null,
    /** The provider whose model list is being refreshed, or `null`. */
    val refreshingId: Long? = null,
    val error: String? = null,
    val notice: String? = null,
)

/**
 * Drives the dedicated Providers destination — list, add/edit/remove, test connection and refresh
 * models (`docs/09-remote-providers.md` §5–§6, R10/R12).
 *
 * The repository owns persistence and the encrypted keys; the network call that fills the model cache
 * is made here, because `:data:store` cannot depend on `:data:sources` (§4).
 */
class ProvidersViewModel(
    private val repository: RemoteProviderRepository,
    private val models: RemoteModelsClient,
) : ViewModel() {

    private val _state = MutableStateFlow(ProvidersUiState())
    val state: StateFlow<ProvidersUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            repository.observeProviders().collect { providers ->
                _state.update { it.copy(providers = providers) }
            }
        }
        viewModelScope.launch {
            repository.observeModels().collect { all ->
                _state.update { it.copy(modelsByProvider = all.groupBy { model -> model.providerId }) }
            }
        }
    }

    // --- editor --------------------------------------------------------------------------------

    fun openAdd() = _state.update { it.copy(editor = ProviderEditorState(), error = null, notice = null) }

    fun openEdit(provider: RemoteProvider) = _state.update {
        it.copy(
            editor = ProviderEditorState(
                providerId = provider.id,
                displayName = provider.displayName,
                baseUrl = provider.baseUrl,
                // The stored key is never read back into the form; a blank field keeps it (R7).
                apiKey = "",
                keyIsSet = provider.hasKey,
            ),
            error = null,
            notice = null,
        )
    }

    fun dismissEditor() = _state.update { it.copy(editor = null) }

    fun setEditorName(value: String) = updateEditor { it.copy(displayName = value, status = null) }

    fun setEditorUrl(value: String) = updateEditor { it.copy(baseUrl = value, status = null) }

    fun setEditorKey(value: String) = updateEditor { it.copy(apiKey = value, status = null) }

    /** Expands or collapses the built-in preset catalog (R12). */
    fun togglePresets() = updateEditor { it.copy(showPresets = !it.showPresets) }

    /** Prefills the name and base URL from a preset; nothing is stored until the user saves. */
    fun applyPreset(preset: KnownProvider) = updateEditor {
        it.copy(displayName = preset.displayName, baseUrl = preset.baseUrl, showPresets = false)
    }

    private fun updateEditor(transform: (ProviderEditorState) -> ProviderEditorState) =
        _state.update { state -> state.editor?.let { state.copy(editor = transform(it)) } ?: state }

    // --- actions -------------------------------------------------------------------------------

    /** A dry run: fetches `GET {baseUrl}/models` with the typed values, without saving anything. */
    fun testConnection() {
        val editor = _state.value.editor ?: return
        if (editor.displayName.isBlank() || editor.baseUrl.isBlank()) {
            setEditorStatus("Enter a name and a base URL first.", isError = true)
            return
        }
        updateEditor { it.copy(busy = true, status = null) }
        viewModelScope.launch {
            try {
                val key = editorKeyOrStored(editor)
                val ids = models.listModels(editor.baseUrl, key)
                setEditorStatus(modelCountStatus(ids.size), isError = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                setEditorStatus(providerFailureReason(failure), isError = true)
            } finally {
                updateEditor { it.copy(busy = false) }
            }
        }
    }

    /**
     * Persists the form and refreshes the model list. The provider is saved even when the model fetch
     * fails — the key can be fixed later — so a save never silently discards the user's input.
     */
    fun saveEditor() {
        val editor = _state.value.editor ?: return
        if (editor.displayName.isBlank() || editor.baseUrl.isBlank()) {
            setEditorStatus("Enter a name and a base URL.", isError = true)
            return
        }
        if (!editor.baseUrl.trim().matches(URL_PATTERN)) {
            setEditorStatus("The base URL must start with http:// or https://.", isError = true)
            return
        }
        updateEditor { it.copy(busy = true, status = null) }
        viewModelScope.launch {
            try {
                val key = editor.apiKey.trim().takeIf(String::isNotEmpty)
                val id = if (editor.providerId == null) {
                    repository.add(editor.displayName, editor.baseUrl, apiKey = key)
                } else {
                    // A blank key on edit leaves the stored key alone (null); typing one replaces it.
                    repository.update(
                        editor.providerId,
                        editor.displayName,
                        editor.baseUrl,
                        apiKey = key,
                    )
                    editor.providerId
                }
                val count = refreshModels(id)
                _state.update {
                    it.copy(editor = null, notice = "Saved ${editor.displayName.trim()}. ${modelCountStatus(count)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                updateEditor { it.copy(busy = false) }
                setEditorStatus(providerFailureReason(failure), isError = true)
            }
        }
    }

    /** Re-fetches one provider's model list, reporting the outcome. */
    fun refresh(provider: RemoteProvider) {
        if (_state.value.refreshingId != null) return
        _state.update { it.copy(refreshingId = provider.id, error = null, notice = null) }
        viewModelScope.launch {
            try {
                val key = repository.apiKey(provider.id)
                val ids = models.listModels(provider.baseUrl, key)
                repository.replaceModels(provider.id, ids)
                _state.update {
                    it.copy(refreshingId = null, notice = "${provider.displayName}: ${modelCountStatus(ids.size)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update {
                    it.copy(refreshingId = null, error = "Couldn't refresh ${provider.displayName}. ${providerFailureReason(failure)}")
                }
            }
        }
    }

    fun remove(provider: RemoteProvider) {
        viewModelScope.launch {
            try {
                repository.remove(provider.id)
                _state.update { it.copy(notice = "Removed ${provider.displayName}.", error = null) }
            } catch (failure: Exception) {
                _state.update { it.copy(error = "Couldn't remove ${provider.displayName}.") }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(error = null, notice = null) }

    // --- helpers -------------------------------------------------------------------------------

    /** Fetches and stores [providerId]'s model list, returning how many ids came back. */
    private suspend fun refreshModels(providerId: Long): Int {
        val provider = repository.find(providerId) ?: return 0
        val ids = models.listModels(provider.baseUrl, repository.apiKey(providerId))
        repository.replaceModels(providerId, ids)
        return ids.size
    }

    private suspend fun editorKeyOrStored(editor: ProviderEditorState): String? =
        editor.apiKey.trim().takeIf(String::isNotEmpty)
            ?: editor.providerId?.let { repository.apiKey(it) }

    private fun setEditorStatus(message: String, isError: Boolean) =
        updateEditor { it.copy(status = message, statusIsError = isError) }

    private fun modelCountStatus(count: Int): String =
        if (count == 1) "1 model available." else "$count models available."

    /**
     * Plain-language copy for a failed `/models` call (`docs/09-remote-providers.md` §3.2), never a
     * raw status code or JSON body.
     */
    private fun providerFailureReason(failure: Exception): String = when (failure) {
        is SourceHttpException -> when (failure.statusCode) {
            401, 403 -> "The provider rejected the key. Check it and try again."
            404 -> "This server has no /models endpoint. You can still add it and type a model id."
            else -> "The provider returned an unexpected response (HTTP ${failure.statusCode})."
        }
        is IOException -> "Couldn't reach the provider. Check your connection and the server address."
        is IllegalArgumentException -> "That doesn't look like a valid base URL."
        else -> "The provider sent a response that couldn't be read."
    }

    class Factory(
        private val repository: RemoteProviderRepository,
        private val models: RemoteModelsClient,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ProvidersViewModel(repository, models) as T
    }

    private companion object {
        val URL_PATTERN = Regex("^https?://.+", RegexOption.IGNORE_CASE)
    }
}

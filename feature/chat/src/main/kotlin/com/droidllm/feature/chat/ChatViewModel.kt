package com.droidllm.feature.chat

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.droidllm.core.model.ChatTarget
import com.droidllm.core.model.ConversationMessage
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.RuntimeSettings
import com.droidllm.core.model.ThermalPressure
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.ChatHistoryRepository
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.RemoteProviderRepository
import com.droidllm.data.store.RuntimeSettingsRepository
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.ImageInput
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Longest generated title taken from a first message before it is cut with an ellipsis. */
private const val TITLE_MAX_LENGTH = 40

/**
 * Share of the context a document may take in a fresh chat, and once context has been used. These
 * budgets are local only: a remote target declares no window (decision: remote context is unlimited)
 * and folds documents in unchecked.
 */
private const val FRESH_CONTEXT_FRACTION = 0.65
private const val ONGOING_CONTEXT_FRACTION = 0.50

/**
 * Most characters read from a document attached on a remote target. Remote context is unlimited, so
 * this is only a memory guard on the composer, not a context budget — a longer file is refused rather
 * than loaded whole.
 */
private const val REMOTE_DOCUMENT_CHARS = 262_144

/** mtmd's image placeholder (`mtmd_default_marker()`), which the Unlimited-OCR-2 projector uses. */
private const val IMAGE_MARKER = "<__media__>"

/**
 * The Unlimited-OCR-2 prompt for one page (`docs/02-router.md` §3): a `<PAGE>` token immediately
 * before the image, then the instruction. The page token has to precede its image, so the marker is
 * written here rather than left to the engine — the engine only prepends a marker when the turn
 * carries none, which would place it ahead of `<PAGE>` and break the model's page bookkeeping.
 */
private const val OCR_PAGE_PROMPT = "<PAGE>${IMAGE_MARKER}Multi page parsing."

/** OCR is transcription, so it is sampled greedily rather than with the chat defaults. */
private val OCR_SAMPLING = SamplingParams(temperature = 0f, topK = 1, topP = 1f)

/** The text file offered for a scan of [name]: the PDF's own name with a `.txt` extension. */
private fun ocrFileName(name: String): String = name.substringBeforeLast('.', name) + ".txt"

/**
 * Drives one chat (`docs/06-ux-flows.md` §4): pick a target (on-device or remote), open it through
 * the right [ChatBackend], stream a reply, and expose the vision/sampler controls.
 *
 * The conversation is multi-turn: every send resends the whole transcript to the engine, which
 * renders it through the model's chat template, so earlier turns shape the reply
 * (`docs/04-engine-api.md` §1). The transcript is mirrored into [ChatHistoryRepository], so a chat
 * survives process death and can be reopened from the history drawer.
 *
 * The UI stays target-agnostic: [ChatBackends.forTarget] hands back the backend that can open the
 * selected target, and everything downstream of `generate` is the same flow either way
 * (`docs/09-remote-providers.md` §2).
 */
class ChatViewModel(
    context: Context,
    private val repository: LocalModelRepository,
    private val history: ChatHistoryRepository,
    private val runtime: RuntimeSettingsRepository,
    private val resolver: ContentResolver,
    private val backends: ChatBackends,
    /** Read so the picker lists every provider's cached models alongside the library (§6). */
    private val remoteProviders: RemoteProviderRepository,
    private val appSettings: AppSettingsRepository,
    /** Read per load so the router sees the device's RAM as it is now, not as it was at startup. */
    private val device: () -> DeviceProfile,
    /** Watches device heat and battery so later loads can run with fewer threads (§4.3 C3). */
    private val thermalMonitor: ThermalMonitor,
) : ViewModel() {

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /** Reads replies aloud on request (`docs/08-improvement-plan.md` §4.1 C1); engine is lazy. */
    private val speech = SpeechController(context)

    /** The latest thermal/battery reading; read at load time to decide how many decode threads to use. */
    private var pressure = ThermalPressure()

    private var activeBackend: ChatBackend? = null
    private var active: OpenResult? = null
    private var generateJob: Job? = null

    /** Whether the newest saved chat has been reopened; only the first load should do it. */
    private var reopened = false

    init {
        viewModelScope.launch {
            combine(
                repository.observeAll()
                    // Projector rows are managed through their LM's pairing, never chatted with directly.
                    .map { models -> models.filter { it.projectorType == null } },
                remoteProviders.observeProviders(),
                remoteProviders.observeModels(),
            ) { models, providers, remoteModels ->
                // One list: the on-device library first, then each provider's cached models
                // (`docs/09-remote-providers.md` §6).
                val byProvider = remoteModels.groupBy { it.providerId }
                models.map { ChatTarget.Local(it) } +
                    providers.flatMap { provider ->
                        byProvider[provider.id].orEmpty().map { ChatTarget.Remote(provider, it) }
                    }
            }.collect { targets ->
                _state.update { current ->
                    val stillSelected = targets.any { it.id == current.selectedTargetId }
                    current.copy(
                        targets = targets,
                        selectedTargetId = if (stillSelected) current.selectedTargetId else null,
                    )
                }
            }
        }
        viewModelScope.launch {
            history.observeConversations().collect { conversations ->
                _state.update { it.copy(conversations = conversations) }
                // Reopen the chat the user was last in, once, so a restart resumes where it left off.
                if (!reopened && conversations.isNotEmpty() && _state.value.conversationId == null) {
                    reopened = true
                    selectConversation(conversations.first().id)
                }
            }
        }
        viewModelScope.launch {
            runtime.observe().collect { settings -> _state.update { it.copy(runtime = settings) } }
        }
        // The read-aloud preference lives in Settings; mirror it so a finished reply can be spoken
        // without the chat screen having to reach into the library flow (`docs/08-improvement-plan.md` §4.1 C1).
        viewModelScope.launch {
            appSettings.observe().collect { settings ->
                _state.update { it.copy(readAloud = settings.readAloud) }
            }
        }
        // Fill the acceleration ladder once at startup, so the runtime screen knows what to offer
        // before anything is loaded (`docs/08-improvement-plan.md` §2 A3).
        viewModelScope.launch {
            val profile = device()
            _state.update {
                it.copy(
                    hasGpuBackend = profile.hasGpuAccelerator,
                    hasNpuBackend = profile.hasNpuAccelerator,
                )
            }
        }
        // Track device heat and battery, so a warm or power-strapped device slows down politely
        // rather than being pushed (`docs/08-improvement-plan.md` §4.3 C3).
        viewModelScope.launch {
            thermalMonitor.pressure.collect { reading ->
                pressure = reading
                _state.update { it.copy(thermalNotice = reading.notice()) }
            }
        }
    }

    // --- model lifecycle -------------------------------------------------------------------------

    fun onTargetSelected(id: String) {
        if (_state.value.selectedTargetId == id) return
        _state.update { it.copy(selectedTargetId = id) }
        val conversationId = _state.value.conversationId
        // The chat remembers what it was last sent with, so reopening it restores the same target;
        // the key holds either kind of target (`docs/09-remote-providers.md` §4, decision R11).
        if (conversationId != null) viewModelScope.launch { history.setTarget(conversationId, id) }
        loadSelected()
    }

    /** Loads a target selected from the repository, including one already selected but unloaded. */
    fun loadTarget(id: String) {
        if (_state.value.selectedTargetId != id) {
            onTargetSelected(id)
        } else if (!_state.value.loaded && !_state.value.loading) {
            loadSelected()
        }
    }

    /**
     * Loads an on-device model picked in the library. The library knows a model by its row id, so
     * this builds the [ChatTarget] key for it (`docs/06-ux-flows.md` §4).
     */
    fun loadLocalModel(id: Long) = loadTarget(ChatTarget.localId(id))

    /**
     * Releases an active session before the library removes the backing files of local model [id].
     * [after] runs only once the model is no longer held by the engine. A remote target is never the
     * one being removed, so it passes straight through.
     */
    fun beforeRemovingModel(id: Long, after: () -> Unit) {
        val selected = _state.value.selectedTarget
        if (selected !is ChatTarget.Local || selected.model.id != id) {
            after()
            return
        }
        viewModelScope.launch {
            unloadInternal()
            _state.update { it.copy(selectedTargetId = null) }
            after()
        }
    }

    /** Loads (or reloads) the selected target through the backend that can open it. */
    fun loadSelected() {
        loadInternal(tryAnyway = false)
    }

    /**
     * Retries the selected load past the router's memory gate (`docs/08-improvement-plan.md` §5 D4):
     * the estimate is uncalibrated, so the user may attempt a model it refused and fall back to a real
     * load error if the device truly cannot hold it.
     */
    fun loadAnyway() {
        loadInternal(tryAnyway = true)
    }

    private fun loadInternal(tryAnyway: Boolean) {
        val target = _state.value.selectedTarget ?: return
        viewModelScope.launch {
            unloadInternal()
            _state.update {
                it.copy(loading = true, error = null, warnings = emptyList(), canTryAnyway = false)
            }

            // Read the device now so the acceleration ladder reflects it (`docs/08-improvement-plan.md` §2 A3).
            val profile = device()
            _state.update {
                it.copy(
                    hasGpuBackend = profile.hasGpuAccelerator,
                    hasNpuBackend = profile.hasNpuAccelerator,
                )
            }

            // The backend owns the target's own open flow: router + load for local, provider config
            // validation for remote (`docs/09-remote-providers.md` §2). A refusal arrives as copy for
            // the banner, so the ViewModel stays out of the router's and the provider's details.
            val backend = backends.forTarget(target)
            val snapshot = _state.value
            val result = backend.open(
                target = target,
                params = OpenParams(
                    tryAnyway = tryAnyway,
                    runtime = snapshot.runtime,
                    imageMaxTokens = snapshot.imageMaxTokens,
                    throttled = pressure.throttled,
                ),
            ) { refusal ->
                _state.update {
                    it.copy(loading = false, error = refusal.message, canTryAnyway = refusal.canTryAnyway)
                }
            }
            if (result == null) return@launch

            activeBackend = backend
            active = result
            val capabilities = result.capabilities
            _state.update {
                it.copy(
                    loading = false,
                    loaded = true,
                    isVisionModel = capabilities.vision,
                    isOcrModel = capabilities.ocr,
                    projectorLoaded = result.session.isProjectorLoaded,
                    // Drives whether the Thinking toggle is offered (§5 D2).
                    supportsThinking = capabilities.thinking,
                    warnings = result.warnings,
                    // Remote declares no window (decision: remote context is unlimited), so this is 0.
                    contextLength = capabilities.contextLength,
                )
            }
        }
    }

    fun unload() {
        viewModelScope.launch { unloadInternal() }
    }

    /** Frees the vision encoder while the LM stays resident (`docs/00-architecture.md` §4). */
    fun unloadProjector() {
        val result = active ?: return
        viewModelScope.launch {
            result.engine.unloadProjector(result.session)
            _state.update { it.copy(projectorLoaded = result.session.isProjectorLoaded) }
        }
    }

    private suspend fun unloadInternal() {
        generateJob?.cancel()
        generateJob = null
        speech.stop()
        val backend = activeBackend
        val result = active
        activeBackend = null
        active = null
        if (backend != null && result != null) {
            runCatching { backend.close(result.session) }
        }
        _state.update {
            it.copy(
                loaded = false,
                isVisionModel = false,
                isOcrModel = false,
                projectorLoaded = false,
                supportsThinking = false,
                generating = false,
                contextLength = 0,
                speakingMessageId = null,
            )
        }
    }

    // --- controls --------------------------------------------------------------------------------

    fun onSystemPromptChange(value: String) {
        _state.update { it.copy(systemPrompt = value) }
        // The persona belongs to the chat, so an edit is remembered with it.
        val conversationId = _state.value.conversationId
        if (conversationId != null) {
            viewModelScope.launch { history.setSystemPrompt(conversationId, value) }
        }
    }

    fun onInputChange(value: String) = _state.update { it.copy(input = value) }

    fun onSamplerChange(value: SamplerSettings) = _state.update { it.copy(sampler = value) }

    /**
     * Persists the runtime knobs. They are load-time settings, so a loaded model is reloaded to pick
     * them up (`docs/04-engine-api.md` §3); the state is updated first so the screen reacts at once.
     */
    fun applyRuntimeSettings(value: RuntimeSettings) {
        _state.update { it.copy(runtime = value) }
        viewModelScope.launch {
            runtime.save(value)
            if (_state.value.loaded) loadSelected()
        }
    }

    /**
     * mtmd fixes the image-token budget when the projector is initialised, so a change while a model
     * is loaded is applied by reloading it (`docs/04-engine-api.md` §3).
     */
    fun onImageMaxTokensChange(value: Int?) {
        if (_state.value.imageMaxTokens == value) return
        _state.update { it.copy(imageMaxTokens = value) }
        if (_state.value.loaded && _state.value.isVisionModel) loadSelected()
    }

    fun onAttachImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val attachments = uris.mapNotNull { uri ->
                runCatching { ImagePreparer.prepare(resolver, uri) }.getOrNull()
            }
            if (attachments.size < uris.size) {
                _state.update { it.copy(error = "One or more images couldn't be read.") }
            }
            _state.update { it.copy(attachments = it.attachments + attachments) }
        }
    }

    fun onRemoveAttachment(index: Int) =
        _state.update { it.copy(attachments = it.attachments.filterIndexed { i, _ -> i != index }) }

    /**
     * Adds a picked text file to the message being written. On a local target the file is
     * size-checked against the context and read no further than the whole window, since anything
     * longer can never be accepted. A remote target declares no window (decision: remote context is
     * unlimited), so the file is read up to a memory guard and folded in unchecked — an over-long
     * prompt is the provider's to report (§3.2).
     */
    fun onAttachDocument(uri: Uri) {
        viewModelScope.launch {
            val remote = _state.value.isRemoteTarget
            val contextLength = _state.value.contextLength
            if (!remote && contextLength <= 0) {
                _state.update { it.copy(attachAlert = "Load a model before adding a document.") }
                return@launch
            }
            val maxChars = if (remote) {
                REMOTE_DOCUMENT_CHARS
            } else {
                DocumentPreparer.charsForTokens(contextLength)
            }
            val name = DocumentPreparer.displayName(resolver, uri) ?: "Document"
            val read = runCatching {
                DocumentPreparer.readText(resolver, uri, maxChars)
            }.getOrElse {
                _state.update { it.copy(attachAlert = "\"$name\" couldn't be read.") }
                return@launch
            }
            val (text, truncated) = read
            if (truncated) {
                val message = if (remote) {
                    "\"$name\" is too large to add. Try a smaller file."
                } else {
                    "\"$name\" is larger than the model's $contextLength-token context, " +
                        "so it can't be added. Try a smaller file."
                }
                _state.update { it.copy(attachAlert = message) }
                return@launch
            }
            foldText(name, text)
        }
    }

    /**
     * Scans a picked PDF into text with the loaded OCR model (`docs/06-ux-flows.md` §4). Each page is
     * rendered and read once, and the recovered text is handed to the screen to save to a file the
     * user picks — it never enters the chat, so no later turn pays for it. Offered only while the OCR
     * model is loaded, since scanning needs its projector and the app holds one model at a time.
     */
    fun onAttachPdf(uri: Uri) {
        if (!_state.value.isOcrModel) {
            _state.update { it.copy(attachAlert = "Load the OCR model to read a PDF.") }
            return
        }
        val backend = activeBackend ?: return
        val result = active ?: return
        if (_state.value.scanning || _state.value.generating) return
        viewModelScope.launch {
            val name = DocumentPreparer.displayName(resolver, uri) ?: "Document"
            val pages = runCatching { PdfPreparer.render(resolver, uri) }.getOrElse {
                _state.update { it.copy(attachAlert = "\"$name\" couldn't be read.") }
                return@launch
            }
            if (pages.isEmpty()) {
                _state.update { it.copy(attachAlert = "\"$name\" has no pages to read.") }
                return@launch
            }
            _state.update { it.copy(scanning = true, scanProgress = null) }
            val text = try {
                scan(backend, result, pages)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                _state.update { it.copy(attachAlert = "\"$name\" couldn't be read.") }
                null
            } finally {
                _state.update { it.copy(scanning = false, scanProgress = null) }
            }
            if (text != null) {
                _state.update {
                    it.copy(pendingOcrSave = PendingOcrSave(suggestedName = ocrFileName(name), text = text))
                }
            }
        }
    }

    /** Reads each rendered page in turn and joins the recovered text. */
    private suspend fun scan(backend: ChatBackend, result: OpenResult, pages: List<ImageInput>): String {
        val builder = StringBuilder()
        pages.forEachIndexed { index, page ->
            _state.update { it.copy(scanProgress = "Scanning page ${index + 1} of ${pages.size}…") }
            val text = OcrOutput.toPlainText(readPage(backend, result, page))
            if (text.isNotEmpty()) {
                if (builder.isNotEmpty()) builder.append("\n\n")
                builder.append(text)
            }
        }
        return builder.toString()
    }

    /** One page through the OCR model; the instruction and the page image ride a single fresh turn. */
    private suspend fun readPage(backend: ChatBackend, result: OpenResult, page: ImageInput): String {
        val prompt = Prompt(turns = listOf(ChatTurn(MessageRole.USER, OCR_PAGE_PROMPT, listOf(page))))
        val output = StringBuilder()
        var failure: EngineError? = null
        backend.generate(result.session, prompt, OCR_SAMPLING).collect { event ->
            when (event) {
                is GenerateEvent.Token -> output.append(event.text)
                is GenerateEvent.Failed -> failure = event.error
                else -> Unit
            }
        }
        failure?.let { throw EngineException(it) }
        return output.toString()
    }

    /**
     * Charges [text] against the context budget and folds it into the composer under a
     * `--- name ---` header. A fresh chat may spend [FRESH_CONTEXT_FRACTION] of the window; once
     * context has been used, [ONGOING_CONTEXT_FRACTION] is the cap so the reply still fits. Text
     * larger than the whole context, or over the cap, is refused with a popup rather than truncated
     * silently.
     *
     * A remote target declares no window (decision: remote context is unlimited), so there is no
     * budget to charge against and the text is folded in untouched.
     */
    private fun foldText(name: String, text: String) {
        val snapshot = _state.value
        if (!snapshot.isRemoteTarget) {
            val contextLength = snapshot.contextLength
            if (contextLength <= 0) {
                _state.update { it.copy(attachAlert = "Load a model before adding a document.") }
                return
            }
            val fileTokens = DocumentPreparer.estimateTokens(text)
            if (fileTokens > contextLength) {
                _state.update {
                    it.copy(
                        attachAlert = "\"$name\" is larger than the model's $contextLength-token " +
                            "context, so it can't be added. Try a smaller file.",
                    )
                }
                return
            }
            val fresh = snapshot.contextUsed == 0
            val fraction = if (fresh) FRESH_CONTEXT_FRACTION else ONGOING_CONTEXT_FRACTION
            val budget = (contextLength * fraction).toInt()
            if (fileTokens > budget) {
                val percent = (fraction * 100).toInt()
                _state.update {
                    it.copy(
                        attachAlert = "\"$name\" needs about $fileTokens tokens, but only $budget " +
                            "($percent% of the context) can be used here. Try a smaller file.",
                    )
                }
                return
            }
        }
        _state.update { state ->
            val prefix = when {
                state.input.isBlank() -> ""
                state.input.endsWith("\n") -> "\n"
                else -> "\n\n"
            }
            state.copy(input = state.input + prefix + "--- $name ---\n" + text.trimEnd())
        }
    }

    fun dismissAttachAlert() = _state.update { it.copy(attachAlert = null) }

    /**
     * Writes a finished scan to the file the user chose in the system save dialog. The screen calls
     * this with the dialog's result; a dismissed dialog arrives as [dismissOcrSave] instead.
     */
    fun saveOcr(uri: Uri) {
        val scan = _state.value.pendingOcrSave ?: return
        viewModelScope.launch {
            val failure = runCatching {
                resolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { it.write(scan.text) }
                    ?: error("The file couldn't be opened.")
            }.exceptionOrNull()
            val name = DocumentPreparer.displayName(resolver, uri) ?: scan.suggestedName
            _state.update {
                it.copy(
                    pendingOcrSave = null,
                    scanNotice = if (failure == null) "Saved $name" else "The scan couldn't be saved.",
                )
            }
        }
    }

    /** Discards a scan whose save dialog the user dismissed. */
    fun dismissOcrSave() = _state.update { it.copy(pendingOcrSave = null) }

    /** Consumes the one-shot scan confirmation once it has been shown. */
    fun clearScanNotice() = _state.update { it.copy(scanNotice = null) }

    fun clearError() = _state.update { it.copy(error = null, canTryAnyway = false) }

    // --- read aloud ------------------------------------------------------------------------------

    /**
     * Reads the assistant turn at [index] aloud (`docs/08-improvement-plan.md` §4.1 C1). Only the
     * answer is spoken — the turn's reasoning and markdown are stripped by [SpeechController] — and a
     * device with no speech engine is a clean no-op.
     */
    fun speakMessage(index: Int) {
        val message = _state.value.messages.getOrNull(index) ?: return
        if (message.role != MessageRole.ASSISTANT) return
        speak(message)
    }

    /** Silences read-aloud and clears the per-message action. */
    fun stopSpeaking() {
        speech.stop()
        _state.update { it.copy(speakingMessageId = null) }
    }

    private fun speak(message: ChatMessage) {
        if (spokenSentences(message.text).isEmpty()) return
        _state.update { it.copy(speakingMessageId = message.id) }
        speech.speak(message.text) {
            _state.update { current ->
                if (current.speakingMessageId == message.id) current.copy(speakingMessageId = null) else current
            }
        }
    }

    override fun onCleared() {
        // Releases the speech service rather than leaving it bound to a dead screen.
        speech.shutdown()
        super.onCleared()
    }

    // --- history ---------------------------------------------------------------------------------

    fun onHistoryOpenChange(open: Boolean) = _state.update { it.copy(historyOpen = open) }

    /** Starts an empty chat; the row is written on the first send, so abandoned chats leave no trace. */
    fun newConversation() {
        stopSpeaking()
        _state.update {
            it.copy(
                conversationId = null,
                messages = emptyList(),
                input = "",
                attachments = emptyList(),
                editingMessageId = null,
                stats = null,
                error = null,
                historyOpen = false,
            )
        }
    }

    /** Reopens a saved chat: its transcript, its persona and the target it was last sent with. */
    fun selectConversation(id: Long) {
        viewModelScope.launch {
            stopSpeaking()
            val conversation = history.findConversation(id) ?: return@launch
            val messages = history.messages(id).map(ConversationMessage::toChatMessage)
            _state.update {
                it.copy(
                    conversationId = id,
                    messages = messages,
                    systemPrompt = conversation.systemPrompt,
                    input = "",
                    attachments = emptyList(),
                    editingMessageId = null,
                    stats = null,
                    error = null,
                    historyOpen = false,
                )
            }
            conversation.targetKey?.let { targetKey ->
                if (_state.value.selectedTargetId != targetKey && _state.value.targets.any { it.id == targetKey }) {
                    onTargetSelected(targetKey)
                }
            }
        }
    }

    fun renameConversation(id: Long, title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch { history.rename(id, trimmed) }
    }

    fun deleteConversation(id: Long) {
        viewModelScope.launch {
            history.delete(id)
            if (_state.value.conversationId == id) newConversation()
        }
    }

    // --- editing ---------------------------------------------------------------------------------

    /**
     * Seeds the composer with the user turn at [index] so it can be corrected and sent again
     * (`docs/06-ux-flows.md` §4). Nothing is stored yet: the transcript is trimmed only when the
     * edited turn is actually sent, so backing out leaves the chat untouched.
     */
    fun editMessage(index: Int) {
        val snapshot = _state.value
        if (snapshot.generating) return
        val message = snapshot.messages.getOrNull(index) ?: return
        if (message.role != MessageRole.USER) return
        _state.update { it.copy(input = message.text, editingMessageId = message.id, error = null) }
    }

    /** Leaves edit mode without changing the transcript or the composer. */
    fun cancelEdit() = _state.update { it.copy(editingMessageId = null) }

    // --- generation ------------------------------------------------------------------------------

    fun send() {
        val snapshot = _state.value
        val backend = activeBackend
        val result = active
        if (!snapshot.canSend || backend == null || result == null) return
        // A new turn supersedes whatever was being read aloud.
        stopSpeaking()

        val text = snapshot.input.trim()
        val attachments = snapshot.attachments
        // An edit replaces the edited turn and everything after it; the same trim Retry uses.
        val editingId = snapshot.editingMessageId
        val editingIndex = editingId
            ?.let { id -> snapshot.messages.indexOfFirst { it.id == id } }
            ?: -1
        val base = if (editingId != null && editingIndex >= 0) {
            snapshot.messages.take(editingIndex)
        } else {
            snapshot.messages
        }

        viewModelScope.launch {
            val conversationId = conversationIdFor(text)
            if (editingId != null && editingIndex >= 0) {
                history.deleteMessagesFrom(conversationId, editingId)
            }

            // Persist before the state update so every rendered turn carries its row id, which is
            // what Retry trims and what the streamed reply is written back to.
            val userId = history.appendMessage(conversationId, MessageRole.USER, text)
            val assistantId = history.appendMessage(conversationId, MessageRole.ASSISTANT, "")

            val turn = ChatMessage(MessageRole.USER, text, attachments, userId)
            val reply = ChatMessage(MessageRole.ASSISTANT, "", id = assistantId)
            val messages = base + turn + reply

            _state.update {
                it.copy(
                    conversationId = conversationId,
                    messages = messages,
                    input = "",
                    attachments = emptyList(),
                    editingMessageId = null,
                    generating = true,
                    phase = GenerationPhase.READING,
                    liveTokensPerSec = null,
                    stats = null,
                    error = null,
                )
            }

            stream(backend, result, messages, reply.id)
        }
    }

    /**
     * Regenerates the reply at [index] (`docs/06-ux-flows.md` §4): the stored turn and everything
     * after it are dropped, so a retry of an earlier reply discards the later exchange too.
     */
    fun retry(index: Int) {
        val snapshot = _state.value
        val backend = activeBackend
        val result = active
        if (snapshot.generating || backend == null || result == null) return
        val message = snapshot.messages.getOrNull(index) ?: return
        if (message.role != MessageRole.ASSISTANT) return
        val conversationId = snapshot.conversationId ?: return
        stopSpeaking()

        viewModelScope.launch {
            history.deleteMessagesFrom(conversationId, message.id)
            val assistantId = history.appendMessage(conversationId, MessageRole.ASSISTANT, "")
            val reply = ChatMessage(MessageRole.ASSISTANT, "", id = assistantId)
            val messages = snapshot.messages.take(index) + reply

            _state.update {
                it.copy(
                    messages = messages,
                    generating = true,
                    phase = GenerationPhase.READING,
                    liveTokensPerSec = null,
                    stats = null,
                    error = null,
                )
            }

            stream(backend, result, messages, reply.id)
        }
    }

    fun stop() {
        stopSpeaking()
        active?.session?.cancel()
    }

    /**
     * Streams a reply into the trailing assistant turn. [messages] already ends with that empty
     * turn; everything before it is the conversation handed to the engine, oldest turn first. The
     * backend is the one the target was opened through, so local and remote share this path.
     */
    private fun stream(
        backend: ChatBackend,
        result: OpenResult,
        messages: List<ChatMessage>,
        assistantId: Long,
    ) {
        val assistantIndex = messages.lastIndex
        val prompt = Prompt(
            turns = messages.dropLast(1).map { it.toChatTurn() },
            system = _state.value.systemPrompt.ifBlank { null },
        )
        val sampler = _state.value.sampler
        val params = SamplingParams(
            temperature = sampler.temperature,
            topK = sampler.topK,
            topP = sampler.topP,
            repeatPenalty = sampler.repeatPenalty,
            // The model's own template decides what to do with this (§5 D2); a model without a
            // thinking-aware template ignores it.
            enableThinking = if (result.session.supportsThinking) sampler.thinking else null,
        )

        generateJob = viewModelScope.launch {
            backend.generate(result.session, prompt, params).collect { event ->
                when (event) {
                    is GenerateEvent.Started -> _state.update {
                        it.copy(phase = GenerationPhase.READING)
                    }
                    is GenerateEvent.Token -> {
                        appendToAssistant(assistantIndex, event.text)
                        // The first token marks the move from reading the prompt to producing text.
                        _state.update { state ->
                            if (state.phase == GenerationPhase.GENERATING) state
                            else state.copy(phase = GenerationPhase.GENERATING)
                        }
                    }
                    is GenerateEvent.Progress -> _state.update {
                        it.copy(liveTokensPerSec = event.tokensPerSec)
                    }
                    is GenerateEvent.Stats -> _state.update {
                        it.copy(
                            stats = "%.1f tok/s · %d out · %d prompt"
                                .format(event.tokensPerSec, event.generatedTokens, event.promptTokens),
                            contextUsed = event.promptTokens + event.generatedTokens,
                            lastGeneratedTokens = event.generatedTokens,
                            tokensPerSec = event.tokensPerSec,
                        )
                    }
                    is GenerateEvent.Finished -> {
                        _state.update {
                            it.copy(
                                generating = false,
                                phase = GenerationPhase.IDLE,
                                liveTokensPerSec = null,
                                projectorLoaded = result.session.isProjectorLoaded,
                            )
                        }
                        saveAssistant(assistantId, assistantIndex)
                        // Read the finished reply aloud when the preference is on
                        // (`docs/08-improvement-plan.md` §4.1 C1).
                        if (_state.value.readAloud) {
                            _state.value.messages.getOrNull(assistantIndex)?.let(::speak)
                        }
                    }
                    is GenerateEvent.Failed -> {
                        _state.update {
                            it.copy(
                                generating = false,
                                phase = GenerationPhase.IDLE,
                                liveTokensPerSec = null,
                                error = event.error.userMessage(),
                            )
                        }
                        // Whatever was streamed before the failure is kept rather than lost.
                        saveAssistant(assistantId, assistantIndex)
                    }
                }
            }
        }
    }

    private fun appendToAssistant(index: Int, text: String) {
        _state.update { current ->
            val messages = current.messages.toMutableList()
            val message = messages.getOrNull(index) ?: return@update current
            messages[index] = message.copy(text = message.text + text)
            current.copy(messages = messages)
        }
    }

    /** Writes a finished reply back to the store; it was inserted empty when the turn began. */
    private suspend fun saveAssistant(id: Long, index: Int) {
        val text = _state.value.messages.getOrNull(index)?.text ?: return
        if (id != 0L) history.updateMessage(id, text)
    }

    /** The chat to write to, creating it (and titling it from [firstMessage]) on the first send. */
    private suspend fun conversationIdFor(firstMessage: String): Long {
        _state.value.conversationId?.let { return it }
        return history.create(
            title = titleFor(firstMessage),
            // The target key is either kind of target, so a chat can hold both local and remote turns (R11).
            targetKey = _state.value.selectedTargetId,
            systemPrompt = _state.value.systemPrompt,
        )
    }
}

/** Maps a stored turn to the rendered one; stored turns carry no images. */
private fun ConversationMessage.toChatMessage() = ChatMessage(role = role, text = text, id = id)

/**
 * One rendered turn as an engine turn. Images ride on the last turn only — earlier turns persist as
 * text, so the model sees the conversation's words but not its pictures
 * (`docs/04-engine-api.md` §1).
 */
private fun ChatMessage.toChatTurn() = ChatTurn(
    role = role,
    text = text,
    images = attachments.map { it.input },
)

/** A short title for a new chat: the first line of its opening message, capped. */
private fun titleFor(firstMessage: String): String {
    val line = firstMessage.lineSequence().firstOrNull(String::isNotBlank)?.trim().orEmpty()
    return if (line.length <= TITLE_MAX_LENGTH) line else line.take(TITLE_MAX_LENGTH - 1).trimEnd() + "…"
}

/** Plain-language copy for the error surfaces (`docs/06-ux-flows.md` §5), never a native message. */
internal fun EngineError.userMessage(): String = when (this) {
    EngineError.ModelNotFound -> "The model file is missing. Import or download it again."
    EngineError.LoadFailedModel -> "This model couldn't be loaded — the file may be corrupt or unsupported."
    EngineError.LoadFailedProjector -> "The projector couldn't be loaded. Check that it matches this model."
    EngineError.OutOfMemory -> "Not enough memory to load this model. Try a smaller quantization."
    EngineError.ContextOverflow -> "The prompt and images are too long for this model's context window."
    EngineError.UnsupportedQuantization -> "This model uses a quantization this build can't decode."
    is EngineError.Unknown -> "Something went wrong: $message"
    // Remote providers (`docs/09-remote-providers.md` §3.2) — plain copy, never a status or body.
    EngineError.RemoteUnreachable ->
        "Couldn't reach the provider. Check your connection and the server address."
    EngineError.RemoteAuthFailed -> "The provider rejected the key. Check it and try again."
    EngineError.RemoteRateLimited -> "The provider is rate-limiting. Wait a moment and try again."
    EngineError.RemoteBadResponse -> "The provider returned an unexpected response."
    EngineError.RemoteContextOverflow ->
        "This message is too long for the provider's context window."
    EngineError.RemoteUnsupportedInput ->
        "This model can't use images. Try a vision-capable model."
}

/**
 * The plain note shown while the device is held back (`docs/08-improvement-plan.md` §4.3 C3), or
 * `null` when it is running at full tilt.
 */
private fun ThermalPressure.notice(): String? = when {
    !throttled -> null
    state.throttled -> "The device is running warm, so replies may be slower until it cools down."
    else -> "The battery is low, so replies may be slower to save power."
}

/** Manual-DI factory for [ChatViewModel], used by the app's container (`docs/00-architecture.md` §2). */
class ChatViewModelFactory(
    private val context: Context,
    private val repository: LocalModelRepository,
    private val history: ChatHistoryRepository,
    private val runtime: RuntimeSettingsRepository,
    private val resolver: ContentResolver,
    private val backends: ChatBackends,
    private val remoteProviders: RemoteProviderRepository,
    private val appSettings: AppSettingsRepository,
    private val device: () -> DeviceProfile,
    private val thermalMonitor: ThermalMonitor,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        ChatViewModel(
            context,
            repository,
            history,
            runtime,
            resolver,
            backends,
            remoteProviders,
            appSettings,
            device,
            thermalMonitor,
        ) as T
}

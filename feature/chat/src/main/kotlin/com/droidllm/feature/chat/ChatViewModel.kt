package com.droidllm.feature.chat

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.droidllm.core.model.AccelerationMode
import com.droidllm.core.model.ConversationMessage
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.KvCacheMode
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.ModelRouter
import com.droidllm.core.model.RouteRequest
import com.droidllm.core.model.RouterError
import com.droidllm.core.model.RuntimeSettings
import com.droidllm.core.model.ThermalPressure
import com.droidllm.data.sources.LocalFileSource
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.ChatHistoryRepository
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.RuntimeSettingsRepository
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.ImageInput
import com.droidllm.engine.api.InferenceEngine
import com.droidllm.engine.api.KvCacheType
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.LoadedModel
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The two engine implementations behind the one contract the UI never branches on
 * (`docs/04-engine-api.md` §1): the router's plan picks which one runs.
 */
class EngineSet(
    val text: InferenceEngine,
    val vision: InferenceEngine,
) {
    fun forPlan(plan: EnginePlan): InferenceEngine =
        if (plan is EnginePlan.Vision) vision else text
}

/** Longest generated title taken from a first message before it is cut with an ellipsis. */
private const val TITLE_MAX_LENGTH = 40

/** Decode threads a warmed-up or power-strapped device is held to until it recovers (`§4.3 C3`). */
private const val THROTTLED_DECODE_THREADS = 4

/** Share of the context a document may take in a fresh chat, and once context has been used. */
private const val FRESH_CONTEXT_FRACTION = 0.65
private const val ONGOING_CONTEXT_FRACTION = 0.50

/** The allowlisted OCR projector (`docs/02-router.md` §3); only its LM can scan a PDF to text. */
private const val OCR_PROJECTOR = "deepseekocr"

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

/**
 * Maps the domain KV-cache preset (`core/model`) onto the engine's cache type
 * (`docs/08-improvement-plan.md` §5.3 D5); the two enums are kept separate so the domain does not
 * depend on the engine module.
 */
private fun KvCacheMode.toEngineKvType(): KvCacheType = when (this) {
    KvCacheMode.F16 -> KvCacheType.F16
    KvCacheMode.Q8_0 -> KvCacheType.Q8_0
    KvCacheMode.PQ2_0M -> KvCacheType.PQ2_0M
}

/** The text file offered for a scan of [name]: the PDF's own name with a `.txt` extension. */
private fun ocrFileName(name: String): String = name.substringBeforeLast('.', name) + ".txt"

/**
 * Drives one chat (`docs/06-ux-flows.md` §4): pick a library model, route it, load it on the right
 * engine, stream a reply, and expose the vision/sampler controls.
 *
 * The conversation is multi-turn: every send resends the whole transcript to the engine, which
 * renders it through the model's chat template, so earlier turns shape the reply
 * (`docs/04-engine-api.md` §1). The transcript is mirrored into [ChatHistoryRepository], so a chat
 * survives process death and can be reopened from the history drawer.
 *
 * The UI stays engine-agnostic: [route] decides text vs vision and [EngineSet] hands back the engine
 * that can execute the plan.
 */
class ChatViewModel(
    context: Context,
    private val repository: LocalModelRepository,
    private val history: ChatHistoryRepository,
    private val runtime: RuntimeSettingsRepository,
    private val localFiles: LocalFileSource,
    private val resolver: ContentResolver,
    private val engines: EngineSet,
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

    private var loadedModel: LoadedModel? = null
    private var activeEngine: InferenceEngine? = null
    private var generateJob: Job? = null

    /** Whether the newest saved chat has been reopened; only the first load should do it. */
    private var reopened = false

    init {
        viewModelScope.launch {
            repository.observeAll()
                // Projector rows are managed through their LM's pairing, never chatted with directly.
                .map { models -> models.filter { it.projectorType == null } }
                .collect { models ->
                    _state.update { current ->
                        val stillSelected = models.any { it.id == current.selectedModelId }
                        current.copy(
                            models = models,
                            selectedModelId = if (stillSelected) current.selectedModelId else null,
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

    fun onModelSelected(id: Long) {
        if (_state.value.selectedModelId == id) return
        _state.update { it.copy(selectedModelId = id) }
        val conversationId = _state.value.conversationId
        if (conversationId != null) viewModelScope.launch { history.setModel(conversationId, id) }
        loadSelected()
    }

    /** Loads a model selected from the repository, including one already selected but unloaded. */
    fun loadModel(id: Long) {
        if (_state.value.selectedModelId != id) {
            onModelSelected(id)
        } else if (!_state.value.loaded && !_state.value.loading) {
            loadSelected()
        }
    }

    /**
     * Releases an active session before the library removes its backing files. [after] runs only
     * once the model is no longer held by the engine.
     */
    fun beforeRemovingModel(id: Long, after: () -> Unit) {
        if (_state.value.selectedModelId != id) {
            after()
            return
        }
        viewModelScope.launch {
            unloadInternal()
            _state.update { it.copy(selectedModelId = null) }
            after()
        }
    }

    /** Loads (or reloads) the selected model on the engine its plan routes to. */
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
        val modelId = _state.value.selectedModelId ?: return
        viewModelScope.launch {
            unloadInternal()
            _state.update {
                it.copy(loading = true, error = null, warnings = emptyList(), canTryAnyway = false)
            }

            val model = repository.findById(modelId)
            if (model == null) {
                _state.update { it.copy(loading = false, error = "This model is no longer in the library.") }
                return@launch
            }

            // Read the device now: it feeds both the router's memory check and the acceleration
            // ladder the load's layer count comes from (`docs/08-improvement-plan.md` §2 A3).
            val profile = device()
            _state.update {
                it.copy(
                    hasGpuBackend = profile.hasGpuAccelerator,
                    hasNpuBackend = profile.hasNpuAccelerator,
                )
            }
            val plan = runCatching { route(model, profile, tryAnyway) }.getOrElse { failure ->
                _state.update { it.copy(loading = false, error = "Couldn't read the model header: ${failure.message}") }
                return@launch
            }
            val contextLength = when (plan) {
                is EnginePlan.Unsupported -> {
                    _state.update {
                        it.copy(
                            loading = false,
                            error = plan.error.message,
                            // A memory refusal is retryable with "Try anyway"; capability refusals are not.
                            canTryAnyway = plan.error is RouterError.InsufficientMemory,
                        )
                    }
                    return@launch
                }
                is EnginePlan.Text -> plan.contextLength
                is EnginePlan.Vision -> plan.contextLength
            }

            val engine = engines.forPlan(plan)
            // The runtime knobs are load-time settings; a requested context length never exceeds
            // what the router already judged this device can hold (docs/04-engine-api.md §5).
            val runtime = _state.value.runtime
            val effectiveContext = runtime.contextLength?.coerceAtMost(contextLength) ?: contextLength
            // If the device is hot or low on battery, hold decode threads back so it isn't pushed
            // (`docs/08-improvement-plan.md` §4.3 C3); this never raises the user's own limit.
            val effectiveThreads = if (pressure.throttled) {
                minOf(runtime.nThreads ?: THROTTLED_DECODE_THREADS, THROTTLED_DECODE_THREADS)
            } else {
                runtime.nThreads
            }
            try {
                val loaded = engine.load(
                    plan = plan,
                    params = LoadParams(
                        contextLength = effectiveContext,
                        nThreads = effectiveThreads,
                        nGpuLayers = runtime.gpuLayerCount(profile),
                        imageMaxTokens = _state.value.imageMaxTokens,
                        // The KV-cache preset (§5.3 D5); F16 leaves the engine default untouched.
                        kvTypeK = runtime.kvCache.toEngineKvType(),
                        kvTypeV = runtime.kvCache.toEngineKvType(),
                    ),
                )
                loadedModel = loaded
                activeEngine = engine
                _state.update {
                    it.copy(
                        loading = false,
                        loaded = true,
                        isVisionModel = plan is EnginePlan.Vision,
                        isOcrModel = plan is EnginePlan.Vision && plan.projectorType == OCR_PROJECTOR,
                        projectorLoaded = loaded.session.isProjectorLoaded,
                        // Drives whether the Thinking toggle is offered (§5 D2).
                        supportsThinking = loaded.session.supportsThinking,
                        warnings = plan.warnings.map { warning -> warning.code },
                        contextLength = effectiveContext,
                    )
                }
            } catch (e: EngineException) {
                _state.update { it.copy(loading = false, error = e.error.userMessage()) }
            }
        }
    }

    fun unload() {
        viewModelScope.launch { unloadInternal() }
    }

    /** Frees the vision encoder while the LM stays resident (`docs/00-architecture.md` §4). */
    fun unloadProjector() {
        val engine = activeEngine ?: return
        val loaded = loadedModel ?: return
        viewModelScope.launch {
            engine.unloadProjector(loaded.session)
            _state.update { it.copy(projectorLoaded = loaded.session.isProjectorLoaded) }
        }
    }

    private suspend fun unloadInternal() {
        generateJob?.cancel()
        generateJob = null
        speech.stop()
        val engine = activeEngine
        val loaded = loadedModel
        loadedModel = null
        activeEngine = null
        if (engine != null && loaded != null) {
            runCatching { engine.unload(loaded.session) }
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
     * Adds a picked text file to the message being written, size-checked against the context. The
     * file is read no further than the whole window, since anything longer can never be accepted.
     */
    fun onAttachDocument(uri: Uri) {
        viewModelScope.launch {
            val contextLength = _state.value.contextLength
            if (contextLength <= 0) {
                _state.update { it.copy(attachAlert = "Load a model before adding a document.") }
                return@launch
            }
            val name = DocumentPreparer.displayName(resolver, uri) ?: "Document"
            val read = runCatching {
                DocumentPreparer.readText(resolver, uri, DocumentPreparer.charsForTokens(contextLength))
            }.getOrElse {
                _state.update { it.copy(attachAlert = "\"$name\" couldn't be read.") }
                return@launch
            }
            val (text, truncated) = read
            if (truncated) {
                _state.update {
                    it.copy(
                        attachAlert = "\"$name\" is larger than the model's $contextLength-token " +
                            "context, so it can't be added. Try a smaller file.",
                    )
                }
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
        val loaded = loadedModel ?: return
        val engine = activeEngine ?: return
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
                scan(engine, loaded, pages)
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
    private suspend fun scan(engine: InferenceEngine, loaded: LoadedModel, pages: List<ImageInput>): String {
        val builder = StringBuilder()
        pages.forEachIndexed { index, page ->
            _state.update { it.copy(scanProgress = "Scanning page ${index + 1} of ${pages.size}…") }
            val text = OcrOutput.toPlainText(readPage(engine, loaded, page))
            if (text.isNotEmpty()) {
                if (builder.isNotEmpty()) builder.append("\n\n")
                builder.append(text)
            }
        }
        return builder.toString()
    }

    /** One page through the OCR model; the instruction and the page image ride a single fresh turn. */
    private suspend fun readPage(engine: InferenceEngine, loaded: LoadedModel, page: ImageInput): String {
        val prompt = Prompt(turns = listOf(ChatTurn(MessageRole.USER, OCR_PAGE_PROMPT, listOf(page))))
        val output = StringBuilder()
        var failure: EngineError? = null
        engine.generate(loaded.session, prompt, OCR_SAMPLING).collect { event ->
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
     */
    private fun foldText(name: String, text: String) {
        val snapshot = _state.value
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

    /** Reopens a saved chat: its transcript, its persona and the model it was last sent with. */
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
            conversation.modelId?.let { modelId ->
                if (_state.value.selectedModelId != modelId && _state.value.models.any { it.id == modelId }) {
                    onModelSelected(modelId)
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
        val loaded = loadedModel
        val engine = activeEngine
        if (!snapshot.canSend || loaded == null || engine == null) return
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

            stream(engine, loaded, messages, reply.id)
        }
    }

    /**
     * Regenerates the reply at [index] (`docs/06-ux-flows.md` §4): the stored turn and everything
     * after it are dropped, so a retry of an earlier reply discards the later exchange too.
     */
    fun retry(index: Int) {
        val snapshot = _state.value
        val loaded = loadedModel
        val engine = activeEngine
        if (snapshot.generating || loaded == null || engine == null) return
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

            stream(engine, loaded, messages, reply.id)
        }
    }

    fun stop() {
        stopSpeaking()
        loadedModel?.session?.cancel()
    }

    /**
     * Streams a reply into the trailing assistant turn. [messages] already ends with that empty
     * turn; everything before it is the conversation handed to the engine, oldest turn first.
     */
    private fun stream(
        engine: InferenceEngine,
        loaded: LoadedModel,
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
            enableThinking = if (loaded.session.supportsThinking) sampler.thinking else null,
        )

        generateJob = viewModelScope.launch {
            engine.generate(loaded.session, prompt, params).collect { event ->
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
                                projectorLoaded = loaded.session.isProjectorLoaded,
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
            modelId = _state.value.selectedModelId,
            systemPrompt = _state.value.systemPrompt,
        )
    }

    // --- routing ---------------------------------------------------------------------------------

    /**
     * Builds the router's request from the stored model (`docs/02-router.md` §1). Only the quant
     * histogram is persisted, so the header is re-parsed here for the authoritative architecture,
     * context length and `clip.*` facts.
     */
    private suspend fun route(model: LocalModel, profile: DeviceProfile, tryAnyway: Boolean): EnginePlan {
        val lmInfo = parseInfo(model.files.firstOrNull { it.role != FileRole.PROJECTOR }?.localPath)
        val projector = model.projectorModelId?.let { repository.findById(it) }
        val projectorInfo = projector?.files?.firstOrNull()?.localPath?.let { parseInfo(it) }
        return ModelRouter.route(
            RouteRequest(
                model = model,
                device = profile,
                lmInfo = lmInfo,
                projector = projector,
                projectorInfo = projectorInfo,
            ),
            tryAnyway = tryAnyway,
        )
    }

    /** The header of a stored file, or `null` if it can no longer be read. */
    private suspend fun parseInfo(path: String?): GgufInfo? = path?.let {
        runCatching { localFiles.inspect(Uri.parse(it)).info }.getOrNull()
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
    private val localFiles: LocalFileSource,
    private val resolver: ContentResolver,
    private val engines: EngineSet,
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
            localFiles,
            resolver,
            engines,
            appSettings,
            device,
            thermalMonitor,
        ) as T
}

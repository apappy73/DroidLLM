package com.droidllm.app

import android.content.Context
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.SourceType
import com.droidllm.data.sources.FileDownloader
import com.droidllm.data.sources.HuggingFaceSource
import com.droidllm.data.sources.LocalFileSource
import com.droidllm.data.sources.ModelScopeSource
import com.droidllm.data.sources.ModelSource
import com.droidllm.data.sources.RemoteModelsClient
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.ChatHistoryRepository
import com.droidllm.data.store.DroidLlmDatabase
import com.droidllm.data.store.KeystoreSecretStore
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.RemoteProviderRepository
import com.droidllm.data.store.RuntimeSettingsRepository
import com.droidllm.data.store.SecretStore
import com.droidllm.data.store.StorageMaintenance
import com.droidllm.engine.impl.AndroidModelFileLocator
import com.droidllm.engine.impl.TextEngine
import com.droidllm.engine.impl.VisionEngine
import com.droidllm.engine.remote.RemoteEngine
import com.droidllm.feature.chat.ChatBackends
import com.droidllm.feature.chat.EngineSet
import com.droidllm.feature.chat.LocalChatBackend
import com.droidllm.feature.chat.RemoteChatBackend
import com.droidllm.feature.chat.ThermalMonitor
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * The app's manual dependency graph (`docs/00-architecture.md` §2, decision: no DI framework).
 *
 * Each long-lived collaborator is built once, lazily, so nothing is constructed until a screen needs
 * it — notably the engines, which start a decode thread each.
 */
class AppContainer(private val context: Context) {

    /** One database for the library and the chat history, opened lazily and shared by both stores. */
    private val database: DroidLlmDatabase by lazy { DroidLlmDatabase.create(context) }

    val repository: LocalModelRepository by lazy { LocalModelRepository(database) }

    val chatHistory: ChatHistoryRepository by lazy { ChatHistoryRepository(database) }

    val runtimeSettings: RuntimeSettingsRepository by lazy { RuntimeSettingsRepository(database) }

    /**
     * Encrypted credential storage (`docs/09-remote-providers.md` §4, decision R7). One AES-GCM key
     * in the Keystore encrypts a private blob holding the Hugging Face token and every provider key.
     */
    val secrets: SecretStore by lazy { KeystoreSecretStore(context) }

    val appSettings: AppSettingsRepository by lazy { AppSettingsRepository(database, secrets) }

    /** Remote providers, their cached model lists and their keys (`docs/09-remote-providers.md` §4). */
    val remoteProviders: RemoteProviderRepository by lazy {
        RemoteProviderRepository(database, secrets)
    }

    val storageMaintenance: StorageMaintenance by lazy { StorageMaintenance.create(database) }

    val modelDirectory: File by lazy { File(context.filesDir, "models") }

    /** App-lifetime scope for background work that is not tied to a screen. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The Hugging Face token, mirrored from storage. The source asks for it synchronously on every
     * request, so it cannot read the database itself; [scope] keeps it current instead, which is why
     * a token saved in Settings takes effect without rebuilding the source.
     */
    @Volatile
    private var hfToken: String? = null

    init {
        // Move a pre-Keystore Hugging Face token out of `app_settings` before the mirror below reads
        // it, so an upgrade keeps the user's existing token (`docs/09-remote-providers.md` §4, R7).
        scope.launch { appSettings.migrateLegacyToken() }
        scope.launch {
            appSettings.observe().collect { settings ->
                hfToken = settings.hfToken?.takeIf(String::isNotBlank)
            }
        }
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * The client the streaming chat runs on (`docs/09-remote-providers.md` §3): a Server-Sent Events
     * reply can idle between tokens for longer than any sane request timeout, so the read timeout is
     * disabled and only the connection timeout bounds a dead server. The one-shot model listing keeps
     * [http]'s 60-second read timeout.
     */
    private val streamingHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    }

    val modelSources: Map<SourceType, ModelSource> by lazy {
        mapOf(
            SourceType.HUGGING_FACE to HuggingFaceSource(http, token = { hfToken }),
            SourceType.MODEL_SCOPE to ModelScopeSource(http),
        )
    }

    val downloader: FileDownloader by lazy { FileDownloader(http, repository) }

    /** Lists a remote provider's models (`docs/09-remote-providers.md` §4) over the shared client. */
    val remoteModels: RemoteModelsClient by lazy { RemoteModelsClient(http) }

    val localFiles: LocalFileSource by lazy {
        // An imported projector is copied into app-private storage, because `mtmd` opens the mmproj
        // by path and a picked content URI has no path the app's uid may open.
        LocalFileSource(
            repository = repository,
            resolver = context.contentResolver,
            projectorDirectory = File(context.filesDir, "projectors"),
            managedModelDirectory = modelDirectory,
        )
    }

    /** The two engine implementations sharing one native build; the router's plan picks which runs. */
    val engines: EngineSet by lazy {
        // Library models are content URIs, which the native loader can't open as a path, so the
        // locator opens them as descriptors (docs/00-architecture.md §3).
        val locator = AndroidModelFileLocator(context.contentResolver)
        EngineSet(text = TextEngine(locator), vision = VisionEngine(locator))
    }

    /** The remote runtime (`docs/09-remote-providers.md` §5); streams over the no-timeout client. */
    private val remoteEngine: RemoteEngine by lazy { RemoteEngine(streamingHttp) }

    /**
     * The backend seam the chat ViewModel opens targets through (`docs/09-remote-providers.md` §2):
     * on-device work runs the router and the native engines, a provider model streams from the server.
     */
    val chatBackends: ChatBackends by lazy {
        ChatBackends(
            local = LocalChatBackend(
                repository = repository,
                localFiles = localFiles,
                engines = engines,
                device = ::device,
            ),
            remote = RemoteChatBackend(providers = remoteProviders, engine = remoteEngine),
        )
    }

    /** Read per load so the router sees current RAM, not the value captured at startup. */
    fun device(): DeviceProfile = AndroidDeviceProfile.read(context)

    /** Watches thermal status and battery so the chat can throttle and explain itself (§4.3 C3). */
    val thermalMonitor: ThermalMonitor by lazy { AndroidThermalMonitor(context) }
}

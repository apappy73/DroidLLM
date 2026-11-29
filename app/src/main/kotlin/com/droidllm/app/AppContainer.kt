package com.droidllm.app

import android.content.Context
import com.droidllm.core.model.DeviceProfile
import com.droidllm.data.sources.LocalFileSource
import com.droidllm.data.store.ChatHistoryRepository
import com.droidllm.data.store.DroidLlmDatabase
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.RuntimeSettingsRepository
import com.droidllm.engine.impl.AndroidModelFileLocator
import com.droidllm.engine.impl.TextEngine
import com.droidllm.engine.impl.VisionEngine
import com.droidllm.feature.chat.EngineSet
import java.io.File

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

    val localFiles: LocalFileSource by lazy {
        // An imported projector is copied into app-private storage, because `mtmd` opens the mmproj
        // by path and a picked content URI has no path the app's uid may open.
        LocalFileSource(
            repository = repository,
            resolver = context.contentResolver,
            projectorDirectory = File(context.filesDir, "projectors"),
        )
    }

    /** The two engine implementations sharing one native build; the router's plan picks which runs. */
    val engines: EngineSet by lazy {
        // Library models are content URIs, which the native loader can't open as a path, so the
        // locator opens them as descriptors (docs/00-architecture.md §3).
        val locator = AndroidModelFileLocator(context.contentResolver)
        EngineSet(text = TextEngine(locator), vision = VisionEngine(locator))
    }

    /** Read per load so the router sees current RAM, not the value captured at startup. */
    fun device(): DeviceProfile = AndroidDeviceProfile.read(context)
}

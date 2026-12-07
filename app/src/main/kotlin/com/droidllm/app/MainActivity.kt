package com.droidllm.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.droidllm.app.ui.SplashScreen
import com.droidllm.app.ui.theme.DroidLlmTheme
import com.droidllm.feature.chat.ChatRoute
import com.droidllm.feature.chat.ContextRoute
import com.droidllm.feature.chat.RuntimeRoute
import com.droidllm.feature.chat.rememberChatViewModel
import com.droidllm.feature.library.AboutRoute
import com.droidllm.feature.library.LicensesRoute
import com.droidllm.feature.library.ModelRepositoryRoute
import com.droidllm.feature.library.ProvidersRoute
import com.droidllm.feature.library.SettingsRoute
import com.droidllm.feature.library.StorageManagerRoute
import com.droidllm.feature.library.rememberLibraryViewModel
import com.droidllm.feature.library.rememberProvidersViewModel
import kotlinx.coroutines.launch
import java.io.File

/**
* One activity hosting the Compose navigation graph (`docs/00-architecture.md` §2). Chat is the
* start destination; repository, storage, runtime and context destinations are pushed from it.
*/
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as DroidLlmApplication).container
        setContent {
            DroidLlmTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    // The graph is built and warmed behind the splash. The splash has no timer: it
                    // stays up until the user taps "Get started", then fades away. `rememberSaveable`
                    // keeps it dismissed across a rotation.
                    var showSplash by rememberSaveable { mutableStateOf(true) }
                    val scope = rememberCoroutineScope()
                    // `null` until the stored acceptance has been read; treated as "accepted" so a
                    // returning user never sees the gate flash, and a first run only needs the few
                    // milliseconds the read takes before it is enforced. `LICENSE_GATE` off disables
                    // the gate regardless.
                    var licenseAccepted by remember { mutableStateOf<Boolean?>(null) }
                    LaunchedEffect(Unit) {
                        licenseAccepted = container.appSettings.current().licenseAccepted
                    }
                    Box(Modifier.fillMaxSize()) {
                        DroidLlmNav(container)
                        AnimatedVisibility(
                            visible = showSplash,
                            exit = fadeOut(animationSpec = tween(durationMillis = 420)),
                        ) {
                            SplashScreen(
                                requireAcceptance = BuildConfig.LICENSE_GATE && licenseAccepted == false,
                                onGetStarted = {
                                    if (BuildConfig.LICENSE_GATE && licenseAccepted != true) {
                                        scope.launch {
                                            container.appSettings.save(
                                                container.appSettings.current()
                                                    .copy(licenseAccepted = true),
                                            )
                                        }
                                    }
                                    showSplash = false
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DroidLlmNav(container: AppContainer) {
    val navController = rememberNavController()
    val context = LocalContext.current
    // One ViewModel for every chat destination, so the loaded model survives navigation.
    val chat = rememberChatViewModel(
        repository = container.repository,
        history = container.chatHistory,
        runtime = container.runtimeSettings,
        backends = container.chatBackends,
        remoteProviders = container.remoteProviders,
        appSettings = container.appSettings,
        device = container::device,
        thermalMonitor = container.thermalMonitor,
    )
    val library = rememberLibraryViewModel(
        repository = container.repository,
        localFiles = container.localFiles,
        sources = container.modelSources,
        downloader = container.downloader,
        appSettings = container.appSettings,
        modelDirectory = container.modelDirectory,
        projectorDirectory = File(context.filesDir, "projectors"),
        storageMaintenance = container.storageMaintenance,
        device = container::device,
    )
    // The dedicated Providers destination keeps its own state (`docs/09-remote-providers.md` §5, R10).
    val providers = rememberProvidersViewModel(
        repository = container.remoteProviders,
        models = container.remoteModels,
    )
    NavHost(navController = navController, startDestination = Destination.CHAT) {
        composable(Destination.CHAT) {
            ChatRoute(
                viewModel = chat,
                onOpenRuntime = { navController.navigate(Destination.RUNTIME) },
                onOpenContext = { navController.navigate(Destination.CONTEXT) },
                onOpenRepository = { navController.navigate(Destination.REPOSITORY) },
                onOpenProviders = { navController.navigate(Destination.PROVIDERS) },
                onOpenSettings = { navController.navigate(Destination.SETTINGS) },
                onOpenAbout = { navController.navigate(Destination.ABOUT) },
            )
        }
        composable(Destination.RUNTIME) {
            RuntimeRoute(viewModel = chat, onBack = { navController.popBackStack() })
        }
        composable(Destination.CONTEXT) {
            ContextRoute(viewModel = chat, onBack = { navController.popBackStack() })
        }
        composable(Destination.REPOSITORY) {
            // The chat state is collected inside the destination that needs it, not at the graph
            // root: collected at `DroidLlmNav` every streamed token would recompose the whole nav
            // graph, including the destinations that are not on screen. Here the collect is scoped to
            // the back-stack entry, so a backgrounded repository stops collecting entirely.
            val chatState by chat.state.collectAsStateWithLifecycle()
            ModelRepositoryRoute(
                viewModel = library,
                loadedModelId = chatState.loadedLocalModelId,
                onBack = { navController.popBackStack() },
                onOpenStorage = { navController.navigate(Destination.STORAGE) },
                onOpenSettings = { navController.navigate(Destination.SETTINGS) },
                onLoadModel = { id ->
                    chat.loadLocalModel(id)
                    navController.popBackStack(Destination.CHAT, inclusive = false)
                },
                onBeforeRemove = chat::beforeRemovingModel,
            )
        }
        composable(Destination.STORAGE) {
            // Same hoisting as the repository destination: only the field this screen needs, read
            // under this entry's lifecycle.
            val chatState by chat.state.collectAsStateWithLifecycle()
            StorageManagerRoute(
                viewModel = library,
                isModelLoaded = chatState.loaded,
                onBack = { navController.popBackStack() },
                onBeforeRemove = chat::beforeRemovingModel,
                onBeforeExport = chat::beforeRemovingModel,
                onClearKvCache = chat::unload,
            )
        }
        composable(Destination.SETTINGS) {
            SettingsRoute(
                viewModel = library,
                onBack = { navController.popBackStack() },
            )
        }
        composable(Destination.PROVIDERS) {
            ProvidersRoute(viewModel = providers, onBack = { navController.popBackStack() })
        }
        composable(Destination.ABOUT) {
            AboutRoute(
                onBack = { navController.popBackStack() },
                onOpenLicenses = { navController.navigate(Destination.LICENSES) },
            )
        }
        composable(Destination.LICENSES) {
            LicensesRoute(onBack = { navController.popBackStack() })
        }
    }
}

private object Destination {
    const val CHAT = "chat"
    const val RUNTIME = "runtime"
    const val CONTEXT = "context"
    const val REPOSITORY = "repository"
    const val STORAGE = "storage"
    const val SETTINGS = "settings"
    const val PROVIDERS = "providers"
    const val ABOUT = "about"
    const val LICENSES = "licenses"
}

package com.droidllm.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.droidllm.app.ui.theme.DroidLlmTheme
import com.droidllm.feature.chat.ChatRoute
import com.droidllm.feature.chat.ContextRoute
import com.droidllm.feature.chat.RuntimeRoute
import com.droidllm.feature.chat.rememberChatViewModel

/**
 * The single activity hosting the Compose navigation graph (`docs/00-architecture.md` §2). Chat is the
 * start destination; the runtime and context screens are pushed from its top bar. Browser/library are
 * added when their milestones start.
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
                    DroidLlmNav(container)
                }
            }
        }
    }
}

@Composable
private fun DroidLlmNav(container: AppContainer) {
    val navController = rememberNavController()
    // One ViewModel for every chat destination, so the loaded model survives navigation.
    val chat = rememberChatViewModel(
        repository = container.repository,
        history = container.chatHistory,
        runtime = container.runtimeSettings,
        localFiles = container.localFiles,
        engines = container.engines,
        device = container::device,
    )
    NavHost(navController = navController, startDestination = Destination.CHAT) {
        composable(Destination.CHAT) {
            ChatRoute(
                viewModel = chat,
                onOpenRuntime = { navController.navigate(Destination.RUNTIME) },
                onOpenContext = { navController.navigate(Destination.CONTEXT) },
            )
        }
        composable(Destination.RUNTIME) {
            RuntimeRoute(viewModel = chat, onBack = { navController.popBackStack() })
        }
        composable(Destination.CONTEXT) {
            ContextRoute(viewModel = chat, onBack = { navController.popBackStack() })
        }
    }
}

private object Destination {
    const val CHAT = "chat"
    const val RUNTIME = "runtime"
    const val CONTEXT = "context"
}

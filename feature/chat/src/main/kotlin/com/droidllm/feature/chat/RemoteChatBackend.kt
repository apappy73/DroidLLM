package com.droidllm.feature.chat

import com.droidllm.core.model.Capabilities
import com.droidllm.core.model.ChatTarget
import com.droidllm.data.store.RemoteProviderRepository
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.Session
import com.droidllm.engine.remote.RemoteEngine
import kotlinx.coroutines.flow.Flow

/**
 * The remote backend (`docs/09-remote-providers.md` §2): it turns a [ChatTarget.Remote] into a
 * [com.droidllm.engine.remote.RemoteSession]. There is nothing to load (R4), so [open] only validates
 * the provider — it still exists and, when it carries a key, that the key is readable — and then
 * hands back a no-op session. The first [generate] is what actually talks to the server.
 */
class RemoteChatBackend(
    private val providers: RemoteProviderRepository,
    private val engine: RemoteEngine,
) : ChatBackend {

    override suspend fun open(
        target: ChatTarget,
        params: OpenParams,
        onRefusal: (OpenRefusal) -> Unit,
    ): OpenResult? {
        val remote = target as? ChatTarget.Remote ?: return null

        // Re-read the provider: the cached row in the target may be stale, or the provider may have
        // been removed since the picker was built.
        val provider = providers.find(remote.provider.id)
        if (provider == null) {
            onRefusal(OpenRefusal("This provider is no longer configured."))
            return null
        }
        if (provider.baseUrl.isBlank()) {
            onRefusal(OpenRefusal("This provider has no server address. Add one to use it."))
            return null
        }
        val key = providers.apiKey(provider.id)
        if (provider.hasKey && key.isNullOrBlank()) {
            onRefusal(OpenRefusal("The stored key couldn't be read. Re-enter it for this provider."))
            return null
        }

        val session = engine.open(
            baseUrl = provider.baseUrl,
            modelId = remote.model.modelId,
            apiKey = key,
            supportsThinking = remote.model.supportsThinking,
        )
        return OpenResult(
            session = session,
            engine = engine,
            capabilities = Capabilities(
                // Images are passed through with no capability probe (decision R8); a server that
                // cannot take them answers with RemoteUnsupportedInput, which the banner shows.
                vision = true,
                // A remote provider has no OCR projector; a PDF can only be folded in as text.
                ocr = false,
                thinking = remote.model.supportsThinking,
                // Remote context is unlimited (decision: remote targets declare no fixed window).
                contextLength = 0,
            ),
            // A remote target has no router plan, so there are no warnings.
            warnings = emptyList(),
        )
    }

    override fun generate(session: Session, prompt: Prompt, params: SamplingParams): Flow<GenerateEvent> =
        engine.generate(session, prompt, params)

    override suspend fun close(session: Session) {
        engine.unload(session)
    }
}

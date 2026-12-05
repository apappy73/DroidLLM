package com.droidllm.core.model

/**
 * One selectable chat model, local or remote (`docs/09-remote-providers.md` §2). The picker holds a
 * single list of these and the chat layer branches on the type through the `ChatBackend` seam — the
 * screen itself never checks which kind it is beyond the source badge.
 */
sealed interface ChatTarget {

    /**
     * Stable key for this target, used by the picker's selection and by the conversation row that
     * remembers what a chat was last sent with (decision R11). It is opaque to the UI.
     */
    val id: String

    val displayName: String

    /** True for a remote target; drives the "cloud" source badge. Not a routing branch. */
    val isRemote: Boolean

    /** A model from the on-device library. */
    data class Local(val model: LocalModel) : ChatTarget {
        override val id: String get() = localId(model.id)
        override val displayName: String get() = model.displayName
        override val isRemote: Boolean get() = false
    }

    /** A model a provider advertises, cached from its `GET /models` (`docs/09-remote-providers.md` §4). */
    data class Remote(
        val provider: RemoteProvider,
        val model: RemoteProviderModel,
    ) : ChatTarget {
        override val id: String get() = "remote:${provider.id}:${model.modelId}"
        override val displayName: String get() = model.displayName
        override val isRemote: Boolean get() = true
    }

    companion object {
        /**
         * The key for an on-device model, built from its row id alone. The library screen knows a
         * model by id, not by [LocalModel], so it needs the key to ask for a load — this keeps the
         * key's shape in one place rather than spelled out at the call site.
         */
        fun localId(modelId: Long): String = "local:$modelId"
    }
}

/**
 * What the opened target can do (`docs/09-remote-providers.md` §2). The chat UI reads these instead
 * of inspecting the router plan or the provider, so a local and a remote target present the same
 * shape.
 */
data class Capabilities(
    /**
     * Whether the image affordance is offered. Local: the plan is a vision plan; remote: always true
     * — images are passed through with no capability probe (decision R8).
     */
    val vision: Boolean,
    /** Whether a picked PDF can be scanned to text (the local `deepseekocr` projector); remote: false. */
    val ocr: Boolean,
    /** Whether the Thinking toggle is offered (`docs/09-remote-providers.md` §7). */
    val thinking: Boolean,
    /**
     * The target's context window in tokens. Remote targets declare no window (decision: remote
     * context is unlimited), so this is `0` there; `0` means "no fixed window".
     */
    val contextLength: Int,
)

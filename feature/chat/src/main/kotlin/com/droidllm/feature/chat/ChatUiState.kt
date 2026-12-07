package com.droidllm.feature.chat

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import com.droidllm.core.model.ChatTarget
import com.droidllm.core.model.Conversation
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.RuntimeSettings
import com.droidllm.engine.api.ImageInput

/**
 * One chat turn (`docs/06-ux-flows.md` §4).
 *
 * `@Immutable` because every field is a read-only `val` and [attachments] is never mutated in place.
 * Without it Compose infers the class unstable — [ChatAttachment] holds a [Bitmap], which the
 * compiler cannot prove stable — and every row in the message list recomposes on each streamed
 * token instead of skipping.
 */
@Immutable
data class ChatMessage(
    val role: MessageRole,
    val text: String,
    /** Attached images, user turns only. Restored turns have none — images are not persisted. */
    val attachments: List<ChatAttachment> = emptyList(),
    /** Row id in the history store; `0` for a turn that has not been saved yet. */
    val id: Long = 0L,
)

/** An image the user attached, kept as both a preview and the engine's decoded pixels. */
@Immutable
data class ChatAttachment(
    val preview: Bitmap,
    val input: ImageInput,
)

/**
 * A finished PDF scan waiting to be written to a file. The recovered text is carried here between the
 * scan and the system save dialog, which the screen launches rather than the ViewModel.
 */
data class PendingOcrSave(
    /** Filename pre-filled in the system save dialog. */
    val suggestedName: String,
    /** The recovered text, written verbatim to the chosen file. */
    val text: String,
)

/**
 * A system-prompt preset offered by the persona picker (`docs/06-ux-flows.md` §4). Picking one sets
 * the conversation's system prompt; the conversation then remembers it.
 */
data class Persona(val name: String, val prompt: String)

/** The built-in personas; the first is the empty "no persona" entry. */
val PERSONAS: List<Persona> = listOf(
    Persona("Default", ""),
    Persona(
        "Concise assistant",
        "Answer briefly and directly. Prefer short sentences and skip preamble.",
    ),
    Persona(
        "Explain like I'm five",
        "Explain using simple words and everyday analogies. Avoid jargon.",
    ),
    Persona(
        "Technical expert",
        "You are a precise technical expert. Be specific, name trade-offs, and show your reasoning.",
    ),
    Persona(
        "Translator",
        "Translate the user's message into English, or into the language they name. Output only the translation.",
    ),
)

/** The sampler knobs the MVP exposes; the rest keep their engine defaults (`docs/04-engine-api.md` §3). */
data class SamplerSettings(
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val repeatPenalty: Float = 1.0f,
    /**
     * Whether a reasoning model should think before answering (`docs/08-improvement-plan.md` §5 D2).
     * Only shown on models whose template honours it ([ChatUiState.supportsThinking]); thinking on is
     * the template's own default.
     */
    val thinking: Boolean = true,
)

/**
 * What a reply is doing right now, so the header can say so (`docs/08-improvement-plan.md` §2 A2):
 * nothing, reading the prompt (after `GenerateEvent.Started`), or producing tokens.
 */
enum class GenerationPhase { IDLE, READING, GENERATING }

/**
 * Everything the chat screen renders.
 *
 * `@Immutable` so the whole state object is a single skipping boundary: the chat destination and the
 * repository/storage destinations that read one field off it are told the type is stable, so a change
 * Compose can prove irrelevant (the class is `data`, so `equals` decides) does not recompose them. The
 * lists it holds ([ChatTarget], [Conversation] from `core` are of unproven stability) would otherwise
 * make this class unstable.
 */
@Immutable
data class ChatUiState(
    /**
     * Selectable chat targets — the on-device library plus every remote provider's models, in one
     * list (`docs/09-remote-providers.md` §6). Projector rows are paired to their LM, never listed.
     */
    val targets: List<ChatTarget> = emptyList(),
    /** The [ChatTarget.id] of the selected target, or `null`; the picker's selection key. */
    val selectedTargetId: String? = null,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    /** The loaded plan is a vision plan, so the vision controls are shown. */
    val isVisionModel: Boolean = false,
    val projectorLoaded: Boolean = false,
    /**
     * Whether the loaded model is an OCR model (Unlimited-OCR-2, `deepseekocr` projector). A picked
     * PDF can only be scanned into text when it is, so the picker offers PDFs only then.
     */
    val isOcrModel: Boolean = false,
    /**
     * Whether the loaded model's template honours `enable_thinking`, so the Thinking toggle is worth
     * showing (`docs/08-improvement-plan.md` §5 D2). False while nothing is loaded.
     */
    val supportsThinking: Boolean = false,
    /** Router warning codes carried by the loaded plan (`docs/02-router.md` §5). */
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    /**
     * Whether [error] is the router's memory refusal, so the banner can offer a "Try anyway" retry
     * that bypasses the (uncalibrated) memory gate (`docs/08-improvement-plan.md` §5 D4).
     */
    val canTryAnyway: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val input: String = "",
    /**
     * The stored user turn being edited, or `null`. Set by Edit, which also seeds [input]; the next
     * send replaces that turn and everything after it (`docs/06-ux-flows.md` §4).
     */
    val editingMessageId: Long? = null,
    val systemPrompt: String = "",
    val attachments: List<ChatAttachment> = emptyList(),
    /** Whether a picked PDF is being scanned to text; while true the composer is held back. */
    val scanning: Boolean = false,
    /** Progress line for the scan in flight ("Scanning page 3 of 10…"), `null` when none is. */
    val scanProgress: String? = null,
    /** A finished scan awaiting the save-location dialog; `null` when none is pending. */
    val pendingOcrSave: PendingOcrSave? = null,
    /** One-shot confirmation shown once a scan has been saved ("Saved notes.txt"); `null` once shown. */
    val scanNotice: String? = null,
    val generating: Boolean = false,
    /** Whether the current reply is reading its prompt or producing tokens (`docs/08-improvement-plan.md` §2 A2). */
    val phase: GenerationPhase = GenerationPhase.IDLE,
    /** Live decode speed of the run in progress; `null` until the first throttled sample arrives. */
    val liveTokensPerSec: Double? = null,
    val stats: String? = null,
    val sampler: SamplerSettings = SamplerSettings(),
    /** Vision-only cap; `null` uses the projector's own default (`LoadParams.imageMaxTokens`). */
    val imageMaxTokens: Int? = null,
    /** Saved chats, most recently touched first (`docs/06-ux-flows.md` §4). */
    val conversations: List<Conversation> = emptyList(),
    /** The chat being written to, or `null` for an unsaved new one. */
    val conversationId: Long? = null,
    /** Whether the history drawer is open. */
    val historyOpen: Boolean = false,
    /** The persisted runtime knobs, edited on the runtime screen (`docs/06-ux-flows.md` §4). */
    val runtime: RuntimeSettings = RuntimeSettings(),
    /**
     * Whether the device offers a GPU / NPU backend, so the runtime screen's acceleration selector
     * can offer or grey out "GPU" and "NPU" (`docs/08-improvement-plan.md` §2 A3). Device
     * capability, not this build's flags; the native side falls back to the CPU either way.
     */
    val hasGpuBackend: Boolean = false,
    val hasNpuBackend: Boolean = false,
    /**
     * Context window the loaded model actually got, in tokens. `0` when nothing is loaded; it is the
     * denominator of the context-inspector bar.
     */
    val contextLength: Int = 0,
    /** Prompt tokens the engine reported for its last run — the best available "context used" figure. */
    val contextUsed: Int = 0,
    /**
     * A message explaining why a picked document was refused (too large for the context, or over the
     * share of it a document may take). Shown as a popup; `null` when there is nothing to say.
     */
    val attachAlert: String? = null,
    /** Tokens generated by the last run. */
    val lastGeneratedTokens: Int = 0,
    /** Decode speed of the last run, in tokens/second; `null` until something has generated. */
    val tokensPerSec: Double? = null,
    /**
     * Whether finished replies are read aloud, mirrored from the saved preference
     * (`docs/08-improvement-plan.md` §4.1 C1). Edited in Settings, not here.
     */
    val readAloud: Boolean = false,
    /** The assistant turn being read aloud, or `null`; drives the per-message Speak/Stop action. */
    val speakingMessageId: Long? = null,
    /**
     * A plain note shown when the device is too warm or the battery too low to run at full tilt, so
     * subsequent loads use fewer threads (`docs/08-improvement-plan.md` §4.3 C3). `null` when nothing
     * is limiting.
     */
    val thermalNotice: String? = null,
) {
    val selectedTarget: ChatTarget? get() = targets.firstOrNull { it.id == selectedTargetId }

    /**
     * The row id of the loaded on-device model, or `null` when nothing is loaded or the loaded
     * target is remote. The library screen marks its "Loaded" row from this, so a remote target
     * simply leaves every on-device model unmarked.
     */
    val loadedLocalModelId: Long? get() = (selectedTarget as? ChatTarget.Local)?.model?.id?.takeIf { loaded }

    /** Whether the selected target is a remote provider model, so the UI can phrase itself for the cloud. */
    val isRemoteTarget: Boolean get() = selectedTarget?.isRemote == true

    val canSend: Boolean get() = loaded && !generating && !scanning && input.isNotBlank()

    /** The persona currently matching [systemPrompt], if it came from the picker unedited. */
    val persona: Persona? get() = PERSONAS.firstOrNull { it.prompt == systemPrompt }
}

package com.droidllm.engine.api

import com.droidllm.core.model.MessageRole

/**
 * One turn in the conversation given to the engine (`docs/04-engine-api.md` §1).
 *
 * @param images raw decoded pixels attached to this turn; only the last turn may carry them.
 */
data class ChatTurn(
    val role: MessageRole,
    val text: String,
    val images: List<ImageInput> = emptyList(),
)

/** The role name llama.cpp's chat templates expect (`docs/04-engine-api.md` §1). */
fun MessageRole.wireName(): String = when (this) {
    MessageRole.USER -> "user"
    MessageRole.ASSISTANT -> "assistant"
}

/**
 * What to generate from (`docs/04-engine-api.md` §1): the conversation so far, oldest turn first,
 * plus an optional system instruction.
 *
 * The caller resends the whole conversation each turn — the engine keeps its KV cache across turns
 * but never the transcript itself, so the model's chat template must render every earlier turn
 * rather than only the latest one (`docs/04-engine-api.md` §1.1, KV-cache reuse). A turn carrying
 * images makes the request multimodal; the engine picks the native path from that and disables reuse
 * for it.
 */
data class Prompt(
    val turns: List<ChatTurn>,
    val system: String? = null,
)

/**
 * One decoded image (`docs/04-engine-api.md` §1). Images are decoded in Kotlin
 * (`BitmapFactory` / `ImageDecoder`) and passed as RGBA bytes — the native side never decodes
 * images (`docs/00-architecture.md` §3, decision D5).
 *
 * @param rgba tightly packed RGBA_8888 pixels, `width * height * 4` bytes long.
 */
data class ImageInput(val rgba: ByteArray, val width: Int, val height: Int) {

    /** Expected byte count of [rgba] for [width] × [height] RGBA_8888 pixels. */
    val byteCount: Int get() = width * height * RGBA_BYTES_PER_PIXEL

    private companion object {
        const val RGBA_BYTES_PER_PIXEL = 4
    }
}

package com.droidllm.core.model

/**
 * Who authored one turn of a conversation (`docs/04-engine-api.md` §1, `docs/06-ux-flows.md` §4).
 *
 * Shared by the engine's [com.droidllm.engine.api.ChatTurn]s and stored chat history so a single
 * role type flows from the persisted message to the rendered prompt.
 */
enum class MessageRole {
    /** The person using the app. */
    USER,

    /** The model's reply. */
    ASSISTANT,
}

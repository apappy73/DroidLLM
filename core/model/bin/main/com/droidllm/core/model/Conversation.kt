package com.droidllm.core.model

import java.time.Instant

/**
 * A saved chat (`docs/06-ux-flows.md` §4, `docs/03-sources-and-store.md` §7, `conversations` table).
 *
 * A conversation owns its messages and the persona ([systemPrompt]) it was started with, so
 * reopening it restores both the transcript and the instruction it was answering under.
 */
data class Conversation(
    /** Primary key; `0` means "not yet persisted". */
    val id: Long = 0L,
    val title: String,
    /** The model the conversation was last sent with, or `null` when none is picked yet. */
    val modelId: Long? = null,
    /** Persona / system instruction for this conversation (blank means none). */
    val systemPrompt: String = "",
    val createdAt: Instant? = null,
    val updatedAt: Instant? = null,
)

/**
 * One saved turn of a [Conversation] (`docs/03-sources-and-store.md` §7,
 * `conversation_messages` table).
 *
 * Only the text is stored: attached images are not persisted, so a restored conversation shows its
 * words but not the pictures the user sent with them.
 */
data class ConversationMessage(
    /** Primary key; `0` means "not yet persisted". */
    val id: Long = 0L,
    val conversationId: Long,
    val role: MessageRole,
    val text: String,
    val createdAt: Instant? = null,
)

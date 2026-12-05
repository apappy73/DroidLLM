package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Room row for one saved chat (`docs/03-sources-and-store.md` §7, `conversations` table).
 *
 * Timestamps are epoch milliseconds. The domain shape is
 * [com.droidllm.core.model.Conversation]; see [toDomain].
 */
@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    /** The chat target last sent with, or `null`; not a foreign key, so deleting a model keeps the chat. */
    val targetKey: String? = null,
    /** Persona / system instruction for this chat. */
    val systemPrompt: String = "",
    val createdAt: Long,
    val updatedAt: Long,
)

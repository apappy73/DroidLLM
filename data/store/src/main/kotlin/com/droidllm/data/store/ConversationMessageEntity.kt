package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room row for one stored turn (`docs/03-sources-and-store.md` §7, `conversation_messages` table).
 *
 * [role] is a [com.droidllm.core.model.MessageRole] name; [createdAt] is epoch milliseconds. The
 * rows cascade-delete with their conversation, so deleting a chat removes its transcript too.
 */
@Entity(
    tableName = "conversation_messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversationId")],
)
data class ConversationMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val conversationId: Long,
    /** [com.droidllm.core.model.MessageRole] name. */
    val role: String,
    val text: String,
    val createdAt: Long,
)

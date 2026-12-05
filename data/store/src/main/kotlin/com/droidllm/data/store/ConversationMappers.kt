package com.droidllm.data.store

import com.droidllm.core.model.Conversation
import com.droidllm.core.model.ConversationMessage
import com.droidllm.core.model.MessageRole
import java.time.Instant

/**
 * Conversions between the chat-history Room rows and the domain types
 * (`docs/03-sources-and-store.md` §7). Timestamps are epoch milliseconds; the role round-trips by
 * name.
 */

fun ConversationEntity.toDomain(): Conversation = Conversation(
    id = id,
    title = title,
    targetKey = targetKey,
    systemPrompt = systemPrompt,
    createdAt = Instant.ofEpochMilli(createdAt),
    updatedAt = Instant.ofEpochMilli(updatedAt),
)

fun ConversationMessageEntity.toDomain(): ConversationMessage = ConversationMessage(
    id = id,
    conversationId = conversationId,
    role = MessageRole.valueOf(role),
    text = text,
    createdAt = Instant.ofEpochMilli(createdAt),
)

fun ConversationMessage.toEntity(): ConversationMessageEntity = ConversationMessageEntity(
    id = id,
    conversationId = conversationId,
    role = role.name,
    text = text,
    createdAt = (createdAt ?: Instant.EPOCH).toEpochMilli(),
)

package com.droidllm.data.store

import androidx.room.withTransaction
import com.droidllm.core.model.Conversation
import com.droidllm.core.model.ConversationMessage
import com.droidllm.core.model.MessageRole
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The single entry point to the saved chat history (`docs/03-sources-and-store.md` §7).
 *
 * It wraps [ConversationDao] so the rest of the app works with domain types only, and owns the
 * `updatedAt` bookkeeping that keeps the drawer's most-recent-first order in step with the
 * transcript.
 */
class ChatHistoryRepository(
    private val db: DroidLlmDatabase,
    /** Injectable so ordering is deterministic in tests; production uses the wall clock. */
    private val clock: () -> Instant = Instant::now,
) {
    private val dao = db.conversationDao()

    // --- reads ---------------------------------------------------------------------------------

    /** Every saved chat, most recently touched first; re-emits on any change. */
    fun observeConversations(): Flow<List<Conversation>> =
        dao.observeConversations().map { rows -> rows.map { it.toDomain() } }

    /** The transcript of one chat, oldest turn first; re-emits as turns are added. */
    fun observeMessages(conversationId: Long): Flow<List<ConversationMessage>> =
        dao.observeMessages(conversationId).map { rows -> rows.map { it.toDomain() } }

    suspend fun findConversation(id: Long): Conversation? = dao.findConversation(id)?.toDomain()

    suspend fun messages(conversationId: Long): List<ConversationMessage> =
        dao.findMessages(conversationId).map { it.toDomain() }

    // --- writes --------------------------------------------------------------------------------

    /** Starts a chat and returns its id; the row is only created once its first turn is sent. */
    suspend fun create(title: String, targetKey: String?, systemPrompt: String): Long {
        val now = clock().toEpochMilli()
        return dao.insertConversation(
            ConversationEntity(
                title = title,
                targetKey = targetKey,
                systemPrompt = systemPrompt,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    /**
     * Appends one turn and bumps the chat's `updatedAt`, so a chat being written to stays at the top
     * of the drawer.
     */
    suspend fun appendMessage(conversationId: Long, role: MessageRole, text: String): Long =
        db.withTransaction {
            val id = dao.insertMessage(
                ConversationMessageEntity(
                    conversationId = conversationId,
                    role = role.name,
                    text = text,
                    createdAt = clock().toEpochMilli(),
                ),
            )
            dao.touch(conversationId, clock().toEpochMilli())
            id
        }

    /** Rewrites a stored turn's text, used once a streamed reply has finished. */
    suspend fun updateMessage(id: Long, text: String) = dao.updateMessageText(id, text)

    suspend fun rename(id: Long, title: String) = dao.renameConversation(id, title, clock().toEpochMilli())

    suspend fun setSystemPrompt(id: Long, systemPrompt: String) =
        dao.setSystemPrompt(id, systemPrompt, clock().toEpochMilli())

    suspend fun setTarget(id: Long, targetKey: String?) = dao.setTarget(id, targetKey, clock().toEpochMilli())

    /** Deletes the chat and, by cascade, its transcript. */
    suspend fun delete(id: Long) = dao.deleteConversation(id)

    /**
     * Drops the turn at [fromId] and everything after it, the trim a Retry needs before the reply is
     * regenerated (`docs/06-ux-flows.md` §4).
     */
    suspend fun deleteMessagesFrom(conversationId: Long, fromId: Long) {
        db.withTransaction {
            dao.deleteMessagesFrom(conversationId, fromId)
            dao.touch(conversationId, clock().toEpochMilli())
        }
    }
}

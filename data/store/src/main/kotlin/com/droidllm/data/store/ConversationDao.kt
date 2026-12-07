package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Reads and writes for the `conversations` and `conversation_messages` tables (`docs/03-sources-and-store.md` §7). */
@Dao
interface ConversationDao {

    // --- conversations -------------------------------------------------------------------------

    /** Every saved chat, most recently touched first; re-emits on any change. */
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun findConversation(id: Long): ConversationEntity?

    @Insert
    suspend fun insertConversation(conversation: ConversationEntity): Long

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renameConversation(id: Long, title: String, updatedAt: Long)

    @Query("UPDATE conversations SET systemPrompt = :systemPrompt, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setSystemPrompt(id: Long, systemPrompt: String, updatedAt: Long)

    /** Records which target (local model or remote model) a chat was last sent with. */
    @Query("UPDATE conversations SET targetKey = :targetKey, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setTarget(id: Long, targetKey: String?, updatedAt: Long)

    /** Bumps `updatedAt` so the most recent chat sorts to the top of the drawer. */
    @Query("UPDATE conversations SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: Long, updatedAt: Long)

    /** Deletes the chat; its messages cascade away with it. */
    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteConversation(id: Long)

    // --- messages ------------------------------------------------------------------------------

    /**
     * The transcript of one chat, oldest turn first, capped at [MAX_MESSAGES_PER_CONVERSATION] of the
     * most recent turns. The cap guards the UI against a pathologically long or corrupt row set; it
     * sits far above any chat that fits a model's context window, so a real transcript is never
     * trimmed. The inner query takes the newest rows and the outer restores oldest-first order.
     */
    @Query(
        "SELECT * FROM (" +
            "SELECT * FROM conversation_messages WHERE conversationId = :conversationId " +
            "ORDER BY id DESC LIMIT $MAX_MESSAGES_PER_CONVERSATION) ORDER BY id ASC",
    )
    fun observeMessages(conversationId: Long): Flow<List<ConversationMessageEntity>>

    /** As [observeMessages], for a one-shot read. */
    @Query(
        "SELECT * FROM (" +
            "SELECT * FROM conversation_messages WHERE conversationId = :conversationId " +
            "ORDER BY id DESC LIMIT $MAX_MESSAGES_PER_CONVERSATION) ORDER BY id ASC",
    )
    suspend fun findMessages(conversationId: Long): List<ConversationMessageEntity>

    @Insert
    suspend fun insertMessage(message: ConversationMessageEntity): Long

    @Query("UPDATE conversation_messages SET text = :text WHERE id = :id")
    suspend fun updateMessageText(id: Long, text: String)

    /**
     * Drops [fromId] and everything after it — the trim a Retry needs before the reply is
     * regenerated. Ids climb with insertion order, so this cuts the tail of the transcript.
     */
    @Query("DELETE FROM conversation_messages WHERE conversationId = :conversationId AND id >= :fromId")
    suspend fun deleteMessagesFrom(conversationId: Long, fromId: Long)

    companion object {
        /**
         * Upper bound on the messages read back for one chat. A conversation that fits a model's
         * context window is far shorter than this, so the bound only ever protects the UI from a
         * runaway or corrupt row set — it never trims a real transcript.
         */
        const val MAX_MESSAGES_PER_CONVERSATION = 4_000
    }
}

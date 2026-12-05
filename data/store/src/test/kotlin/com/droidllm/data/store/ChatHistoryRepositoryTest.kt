package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.MessageRole
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Exercises [ChatHistoryRepository] against a real in-memory Room database, so the SQL, the foreign
 * keys and the cascade are all covered — not just the Kotlin logic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatHistoryRepositoryTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: ChatHistoryRepository
    private var now = Instant.ofEpochMilli(1_000)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = ChatHistoryRepository(db) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `create stores the chat with its persona and target`() = runTest {
        val id = repository.create(title = "Hello", targetKey = "local:7", systemPrompt = "Be brief")

        val stored = repository.findConversation(id)!!
        assertEquals("Hello", stored.title)
        assertEquals("local:7", stored.targetKey)
        assertEquals("Be brief", stored.systemPrompt)
    }

    @Test
    fun `appendMessage keeps the transcript in send order`() = runTest {
        val id = repository.create(title = "T", targetKey = null, systemPrompt = "")

        repository.appendMessage(id, MessageRole.USER, "hi")
        repository.appendMessage(id, MessageRole.ASSISTANT, "hello")
        repository.appendMessage(id, MessageRole.USER, "again")

        val messages = repository.observeMessages(id).first()
        assertEquals(listOf("hi", "hello", "again"), messages.map { it.text })
        assertEquals(
            listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER),
            messages.map { it.role },
        )
    }

    @Test
    fun `updateMessage rewrites a streamed reply in place`() = runTest {
        val id = repository.create(title = "T", targetKey = null, systemPrompt = "")
        val replyId = repository.appendMessage(id, MessageRole.ASSISTANT, "")

        repository.updateMessage(replyId, "the finished answer")

        assertEquals("the finished answer", repository.messages(id).single().text)
    }

    @Test
    fun `deleteMessagesFrom drops the turn and everything after it`() = runTest {
        val id = repository.create(title = "T", targetKey = null, systemPrompt = "")
        repository.appendMessage(id, MessageRole.USER, "first")
        val replyId = repository.appendMessage(id, MessageRole.ASSISTANT, "answer")
        repository.appendMessage(id, MessageRole.USER, "second")

        repository.deleteMessagesFrom(id, replyId)

        assertEquals(listOf("first"), repository.messages(id).map { it.text })
    }

    @Test
    fun `deleting a chat cascades its messages away`() = runTest {
        val id = repository.create(title = "T", targetKey = null, systemPrompt = "")
        repository.appendMessage(id, MessageRole.USER, "hi")

        repository.delete(id)

        assertTrue(repository.messages(id).isEmpty())
        assertTrue(repository.observeConversations().first().isEmpty())
    }

    @Test
    fun `the drawer lists the most recently touched chat first`() = runTest {
        val older = repository.create(title = "older", targetKey = null, systemPrompt = "")
        now = Instant.ofEpochMilli(2_000)
        val newer = repository.create(title = "newer", targetKey = null, systemPrompt = "")

        assertEquals(listOf(newer, older), repository.observeConversations().first().map { it.id })

        // Writing into the older chat brings it back to the top.
        now = Instant.ofEpochMilli(3_000)
        repository.appendMessage(older, MessageRole.USER, "hello again")

        assertEquals(listOf(older, newer), repository.observeConversations().first().map { it.id })
    }

    @Test
    fun `rename and setSystemPrompt are remembered`() = runTest {
        val id = repository.create(title = "untitled", targetKey = null, systemPrompt = "")

        repository.rename(id, "Trip planning")
        repository.setSystemPrompt(id, "Answer in bullet points")
        repository.setTarget(id, "local:42")

        val stored = repository.findConversation(id)!!
        assertEquals("Trip planning", stored.title)
        assertEquals("Answer in bullet points", stored.systemPrompt)
        assertEquals("local:42", stored.targetKey)
    }
}

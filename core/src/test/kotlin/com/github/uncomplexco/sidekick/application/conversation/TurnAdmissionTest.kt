package com.github.uncomplexco.sidekick.application.conversation

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.turn.TurnAdmission
import com.github.uncomplexco.sidekick.application.turn.TurnAdmissionDecision
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import org.junit.jupiter.api.Test

class TurnAdmissionTest {
    private val chatSessions = InMemoryChatSessions()

    @Test
    fun `app mention in channel root creates session from message id`() {
        // Arrange
        val policy = policy()
        val message = message(IncomingMessageType.EXPLICIT_MENTION, id = "1700000000.001")
        val conversationId = ChatConversationId(channelId = "C123")

        // Act
        val decision = trigger(policy, conversationId, message)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("C123", "1700000000.001"), handle.conversationId)
        assertEquals(false, handle.seedHistory)
        assertEquals(true, handle.explicitMention)
    }

    @Test
    fun `app mention in thread continues thread session and seeds history`() {
        // Arrange
        val policy = policy()
        val message = message(IncomingMessageType.EXPLICIT_MENTION)
        val conversationId = ChatConversationId(channelId = "C123", threadId = "1700000000.000")

        // Act
        val decision = trigger(policy, conversationId, message)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("C123", "1700000000.000"), handle.conversationId)
        assertEquals(true, handle.seedHistory)
        assertEquals(true, handle.explicitMention)
    }

    @Test
    fun `passive channel root message is ignored`() {
        // Arrange
        val policy = policy()
        val message = message(IncomingMessageType.PASSIVE_MESSAGE)
        val conversationId = ChatConversationId(channelId = "C123")

        // Act
        val decision = trigger(policy, conversationId, message)

        // Assert
        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `passive thread message without existing session is ignored`() {
        // Arrange
        val policy = policy()
        val message = message(IncomingMessageType.PASSIVE_MESSAGE)
        val conversationId = ChatConversationId(channelId = "C123", threadId = "1700000000.000")

        // Act
        val decision = trigger(policy, conversationId, message)

        // Assert
        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `passive thread message with unsubscribed session is ignored`() {
        // Arrange
        chatSessions.sessions.insert("C123:1700000000.000", null, Instant.EPOCH)
        val message = message(IncomingMessageType.PASSIVE_MESSAGE)
        val conversationId = ChatConversationId(channelId = "C123", threadId = "1700000000.000")

        // Act
        val decision = trigger(policy(), conversationId, message)

        // Assert
        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `assistant message continues thread session and seeds history`() {
        // Arrange
        val policy = policy()
        val message = message(IncomingMessageType.ASSISTANT_MESSAGE)
        val conversationId = ChatConversationId(channelId = "D123", threadId = "1700000000.000")

        // Act
        val decision = trigger(policy, conversationId, message)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("D123", "1700000000.000"), handle.conversationId)
        assertEquals(true, handle.seedHistory)
        assertEquals(false, handle.explicitMention)
    }

    @Test
    fun `unthreaded slack assistant message keeps history seeding semantics`() {
        val policy = policy()
        val message = message(IncomingMessageType.ASSISTANT_MESSAGE)
        val conversationId = ChatConversationId(channelId = "D123")

        val decision = trigger(policy, conversationId, message)

        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("D123", ""), handle.conversationId)
        assertEquals(true, handle.seedHistory)
    }

    @Test
    fun `discord direct message uses real channel as session and requests history seeding`() {
        val policy = policy()
        val message = message(IncomingMessageType.ASSISTANT_MESSAGE)
        val conversationId =
            ChatConversationId(
                channelId = "123456789012345678",
                platform = ChatPlatform.DISCORD,
                kind = ChatConversationKind.DIRECT_MESSAGE,
            )

        val decision = trigger(policy, conversationId, message)

        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("123456789012345678", ""), handle.conversationId)
        assertEquals(true, handle.seedHistory)
        assertEquals(false, handle.explicitMention)
    }

    @Test
    fun `empty batch is ignored`() {
        // Arrange
        val policy = policy()
        val conversationId = ChatConversationId(channelId = "C123")
        val messages = emptyList<IncomingMessage>()

        // Act
        val decision = trigger(policy, conversationId, messages)

        // Assert
        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `batch with only ignored messages is ignored`() {
        // Arrange
        val policy = policy()
        val conversationId = ChatConversationId(channelId = "C123")
        val messages =
            listOf(
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.001"),
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.002"),
            )

        // Act
        val decision = trigger(policy, conversationId, messages)

        // Assert
        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `passive thread batch with a SQL route continues without seeding`() {
        // Arrange
        val conversationId = ConversationId("C123", "1700000000.000")
        chatSessions.sessions.insert("C123:1700000000.000", null, Instant.EPOCH)
        chatSessions.subscriptions.subscribe(
            "C123:1700000000.000",
            SubscriptionSource("slack:Thread", "C123:1700000000.000"),
        )
        val chatConversationId = ChatConversationId(channelId = "C123", threadId = "1700000000.000")
        val messages =
            listOf(
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.001"),
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.002"),
            )

        // Act
        val decision = trigger(policy(), chatConversationId, messages)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(conversationId, handle.conversationId)
        assertEquals(false, handle.seedHistory)
        assertEquals(false, handle.explicitMention)
    }

    @Test
    fun `thread batch aggregates explicit mention and seed history with any true`() {
        // Arrange
        val policy = policy()
        val conversationId = ChatConversationId(channelId = "C123", threadId = "1700000000.000")
        val messages =
            listOf(
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.001"),
                message(IncomingMessageType.EXPLICIT_MENTION, id = "1700000000.002"),
            )

        // Act
        val decision = trigger(policy, conversationId, messages)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("C123", "1700000000.000"), handle.conversationId)
        assertEquals(true, handle.seedHistory)
        assertEquals(true, handle.explicitMention)
    }

    @Test
    fun `batch ignores ignored messages when at least one message should handle`() {
        // Arrange
        val policy = policy()
        val conversationId = ChatConversationId(channelId = "C123")
        val messages =
            listOf(
                message(IncomingMessageType.PASSIVE_MESSAGE, id = "1700000000.001"),
                message(IncomingMessageType.EXPLICIT_MENTION, id = "1700000000.002"),
            )

        // Act
        val decision = trigger(policy, conversationId, messages)

        // Assert
        val handle = assertIs<TurnAdmissionDecision.Admitted>(decision)
        assertEquals(ConversationId("C123", "1700000000.002"), handle.conversationId)
        assertEquals(false, handle.seedHistory)
        assertEquals(true, handle.explicitMention)
    }

    @Test
    fun `batch with multiple handled conversation ids is rejected`() {
        // Arrange
        val policy = policy()
        val conversationId = ChatConversationId(channelId = "C123")
        val messages =
            listOf(
                message(IncomingMessageType.EXPLICIT_MENTION, id = "1700000000.001"),
                message(IncomingMessageType.EXPLICIT_MENTION, id = "1700000000.002"),
            )

        // Act / Assert
        assertFailsWith<IllegalArgumentException> { trigger(policy, conversationId, messages) }
    }

    private fun policy(): TurnAdmission = TurnAdmission(chatSessions.chatSubscriptions)

    private fun trigger(
        policy: TurnAdmission,
        conversationId: ChatConversationId,
        message: IncomingMessage,
    ): TurnAdmissionDecision = policy.admit(IncomingBatch(conversationId, listOf(message)))

    private fun trigger(
        policy: TurnAdmission,
        conversationId: ChatConversationId,
        messages: List<IncomingMessage>,
    ): TurnAdmissionDecision = policy.admit(IncomingBatch(conversationId, messages))

    private fun message(
        trigger: IncomingMessageType,
        id: String = "1700000000.002",
    ): IncomingMessage =
        IncomingMessage(
            id = id,
            createdAtMs = 2,
            sender = author(),
            text = "hello",
            type = trigger,
        )

    private fun author(): MessageAuthor = MessageAuthor(username = "U123", fullName = "User")
}

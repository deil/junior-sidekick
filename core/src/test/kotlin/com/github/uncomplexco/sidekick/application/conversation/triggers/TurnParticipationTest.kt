package com.github.uncomplexco.sidekick.application.conversation.triggers

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.ConversationHistory
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.LlmParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.ParticipationClassifierInput
import com.github.uncomplexco.sidekick.application.turn.ParticipationClassifierMessage
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationDecision
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationInput
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationReason
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class TurnParticipationTest {
    @TempDir lateinit var dir: Path
    private val conversationId = ConversationId("C123", "thread1")
    private val priorReply =
        SessionMessage(
            id = "a1",
            role = SessionMessageRole.ASSISTANT,
            text = "The deployment is ready.",
            createdAtMs = 1,
        )

    @Nested
    inner class BatchParticipation {
        @Test
        fun `ambiguous batch delegates all messages including skipped inputs with authors and shared history`() =
            runBlocking {
                // Arrange
                val config = config()
                val llm = mock(LlmParticipationClassifier::class.java)
                val participation =
                    TurnParticipation(config, DeterministicParticipationClassifier(), llm)
                val messages =
                    listOf(
                        incoming("m1", "thanks", "alice"),
                        incoming("m2", "what do you mean?", "bob"),
                        incoming("m3", "", "alice"),
                    )
                val conversation = conversation(config, listOf(priorReply))
                val expectedInput =
                    ParticipationClassifierInput(
                        messages =
                            listOf(
                                ParticipationClassifierMessage(
                                    "thanks",
                                    MessageAuthor("alice", "alice"),
                                ),
                                ParticipationClassifierMessage(
                                    "what do you mean?",
                                    MessageAuthor("bob", "bob"),
                                ),
                                ParticipationClassifierMessage("", MessageAuthor("alice", "alice")),
                            ),
                        botUser = MessageAuthor("sidekick", "Sidekick"),
                        messageHistory = listOf(priorReply),
                        hasAssistantHistory = true,
                        conversationId = conversationId,
                    )
                val expectedDecision =
                    TurnParticipationDecision.Respond(TurnParticipationReason.CLASSIFIER)
                `when`(llm.classify(expectedInput)).thenReturn(expectedDecision)

                // Act
                val decision = participation.decide(TurnParticipationInput(messages, conversation))

                // Assert
                verify(llm).classify(expectedInput)
                assertEquals(expectedDecision, decision)
            }

        @Test
        fun `earlier explicit mention responds even when last message is an acknowledgment`() =
            runBlocking {
                // Arrange
                val config = config()
                val llm = mock(LlmParticipationClassifier::class.java)
                val participation =
                    TurnParticipation(config, DeterministicParticipationClassifier(), llm)
                val messages =
                    listOf(
                        incoming("m1", "help", type = IncomingMessageType.EXPLICIT_MENTION),
                        incoming("m2", "thanks"),
                    )
                val conversation = conversation(config)

                // Act
                val decision = participation.decide(TurnParticipationInput(messages, conversation))

                // Assert
                assertEquals(
                    TurnParticipationDecision.Respond(TurnParticipationReason.EXPLICIT_MENTION),
                    decision,
                )
                verifyNoInteractions(llm)
            }

        @Test
        fun `private batch responds without prior assistant history`() = runBlocking {
            // Arrange
            val config = config()
            val llm = mock(LlmParticipationClassifier::class.java)
            val participation =
                TurnParticipation(config, DeterministicParticipationClassifier(), llm)
            val messages =
                listOf(
                    incoming("m1", "thanks", type = IncomingMessageType.ASSISTANT_MESSAGE),
                    incoming("m2", "help with this", type = IncomingMessageType.ASSISTANT_MESSAGE),
                )
            val conversation = conversation(config)

            // Act
            val decision = participation.decide(TurnParticipationInput(messages, conversation))

            // Assert
            assertEquals(
                TurnParticipationDecision.Respond(TurnParticipationReason.PRIVATE_MESSAGE),
                decision,
            )
            verifyNoInteractions(llm)
        }
    }

    private fun config() =
        AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
            it.botUsername = "sidekick"
        }

    private fun incoming(
        id: String,
        text: String,
        author: String = "alice",
        type: IncomingMessageType = IncomingMessageType.PASSIVE_MESSAGE,
    ) = IncomingMessage(id, 2, MessageAuthor(author, author), text, type)

    @Nested
    inner class LlmDelegation {
        @Test
        fun `ambiguous message calls llm classifier with its author and shared context`() =
            runBlocking {
                // Arrange
                val config = config()
                val llmClassifier = mock(LlmParticipationClassifier::class.java)
                val participation =
                    TurnParticipation(config, DeterministicParticipationClassifier(), llmClassifier)
                val message =
                    IncomingMessage(
                        id = "m1",
                        createdAtMs = 2,
                        sender = MessageAuthor("U123", "User"),
                        text = "what do you mean by that?",
                        type = IncomingMessageType.PASSIVE_MESSAGE,
                    )
                val conversation = conversation(config, listOf(priorReply))
                val classifierInput =
                    ParticipationClassifierInput(
                        messages =
                            listOf(ParticipationClassifierMessage(message.text, message.sender)),
                        botUser = MessageAuthor("sidekick", "Sidekick"),
                        messageHistory = listOf(priorReply),
                        hasAssistantHistory = true,
                        conversationId = conversationId,
                    )
                val expectedDecision =
                    TurnParticipationDecision.Respond(
                        TurnParticipationReason.CLASSIFIER,
                        "follow-up question",
                    )
                `when`(llmClassifier.classify(classifierInput)).thenReturn(expectedDecision)

                // Act
                val decision =
                    participation.decide(TurnParticipationInput(listOf(message), conversation))

                // Assert
                verify(llmClassifier).classify(classifierInput)
                assertEquals(expectedDecision, decision)
            }
    }

    private fun conversation(
        config: AgentConfig,
        history: List<SessionMessage> = emptyList(),
    ): ConversationContext =
        ConversationContext(
            conversationId = conversationId,
            virtualPaths =
                virtualPathsFactory(config, ChatPlatform.SLACK).forConversation(conversationId),
            history =
                ConversationHistory(
                    compactions = emptyList(),
                    messages = history,
                    hasKoogMessages = false,
                ),
        )
}

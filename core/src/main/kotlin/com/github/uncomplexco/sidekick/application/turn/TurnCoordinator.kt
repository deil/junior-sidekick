package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.application.agent.AgentSteering
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.skills.SkillsCatalog
import com.github.uncomplexco.sidekick.application.agent.skills.detectUserSkillInvocation
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatTurn
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.chat.sourceScope
import com.github.uncomplexco.sidekick.application.context.ProjectConfigurationException
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ExplicitSkillInvocation
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.Automation
import com.github.uncomplexco.sidekick.application.stats.TurnStats
import com.github.uncomplexco.sidekick.application.utils.Loggers
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import org.springframework.stereotype.Component

@Component
class TurnCoordinator(
    private val sessions: SessionManager,
    private val participation: TurnParticipation,
    private val agent: AgentTurnExecutor,
    private val skills: SkillsCatalog,
) {
    suspend fun run(trigger: TurnTrigger, inbox: SteeringInbox? = null) {
        val chatTurn =
            when (trigger) {
                is TurnTrigger.Incoming ->
                    trigger.chat.openTurn(trigger.events.firstOrNull() ?: return)
                is TurnTrigger.Automated -> trigger.chat.openTurn(trigger.destination)
            }
        try {
            when (trigger) {
                is TurnTrigger.Incoming ->
                    runIncoming(
                        trigger.conversationId,
                        trigger.events,
                        trigger.chat,
                        chatTurn,
                        inbox,
                    )
                is TurnTrigger.Automated -> runAutomation(trigger, chatTurn)
            }
        } catch (error: ProjectConfigurationException) {
            log.warn("Turn rejected: {}", error.message, error)
            chatTurn.delivery.deliverRuntimeFailure(error)
        }
    }

    private suspend fun runIncoming(
        conversationId: ConversationId,
        events: List<ChatMessageEvent>,
        chat: ChatPlatformAdapter,
        chatTurn: ChatTurn,
        inbox: SteeringInbox?,
    ) {
        val (delivery, lifecycle) = chatTurn
        val stopped =
            try {
                lifecycle.begin()
                processIncoming(conversationId, events, chat, chatTurn, inbox)
            } finally {
                lifecycle.end()
            }
        if (stopped) recordStoppedAck(conversationId, delivery)
    }

    private suspend fun recordStoppedAck(
        conversationId: ConversationId,
        delivery: ResponseDelivery,
    ) {
        val published = delivery.deliverStoppedAck()
        sessions.recordAssistantReply(
            conversationId = conversationId,
            text = ResponseDelivery.STOP_ACK,
            replyId = published.messageId,
            createdAtMs = published.timestamp,
            originalMessageIds = emptyList(),
            inputTokensConsumed = 0,
            outputTokensConsumed = 0,
        )
    }

    private suspend fun runAutomation(trigger: TurnTrigger.Automated, chatTurn: ChatTurn) {
        val turnStartedAt = TimeSource.Monotonic.markNow()

        try {
            chatTurn.lifecycle.begin()
            val project = sessions.resolveProjectContext(trigger.conversationId)
            val currentMessage = automationMessage(trigger.automation, trigger.startedAtMs)
            val turn =
                sessions.recordIncomingMessages(
                    conversationId = trigger.conversationId,
                    seedHistory = false,
                    historyLoader = { emptyList() },
                    messages = listOf(currentMessage),
                    files = emptyList(),
                    project = project,
                    headless = true,
                )
            executeAgentTurn(trigger.conversationId, turn, trigger.chat, chatTurn, turnStartedAt)
        } finally {
            chatTurn.lifecycle.end()
        }
    }

    private suspend fun processIncoming(
        conversationId: ConversationId,
        events: List<ChatMessageEvent>,
        chat: ChatPlatformAdapter,
        chatTurn: ChatTurn,
        inbox: SteeringInbox?,
    ): Boolean {
        val turnStartedAt = TimeSource.Monotonic.markNow()
        val first = events.first()
        val messages = events.map { it.message }
        val project = sessions.resolveProjectContext(conversationId)
        val (currentMessages, attachedFiles) = prepareMessages(messages, chat, conversationId)

        sessions.compactIfNeeded(conversationId) { hook ->
            when (hook) {
                SessionContextCompactor.CompactionHook.PreCompaction ->
                    chatTurn.lifecycle.progress("Compacting conversation...")
                SessionContextCompactor.CompactionHook.PostCompaction ->
                    chatTurn.lifecycle.progress()
            }
        }

        val turn =
            sessions.recordIncomingMessages(
                conversationId = conversationId,
                seedHistory = shouldSeedHistory(first, messages),
                historyLoader = { chat.loadHistory(first, it) },
                messages = currentMessages,
                files = attachedFiles,
                project = project,
                chatSource = first.sourceScope(chat.platform),
            )
        val participationDecision =
            participation.decide(
                TurnParticipationInput(
                    messages = messages,
                    turn = turn,
                )
            )

        return when (participationDecision) {
            is TurnParticipationDecision.Respond ->
                respondToIncoming(events, turn, chat, chatTurn, turnStartedAt, inbox)

            is TurnParticipationDecision.Skip -> {
                log.debug(
                    "Skipping reply for message ids={}: {} {}",
                    messages.map { it.id },
                    participationDecision.reason,
                    participationDecision.detail,
                )
                sessions.markMessagesSkipped(
                    conversationId = conversationId,
                    messageIds = messages.map { it.id },
                    reason = participationDecision.reason.toString(),
                )
                false
            }
        }
    }

    private fun shouldSeedHistory(
        first: ChatMessageEvent,
        messages: List<IncomingMessage>,
    ): Boolean {
        val invitations = messages.filter { it.type != IncomingMessageType.PASSIVE_MESSAGE }
        if (invitations.isEmpty()) return false
        return first.threadId != null ||
            invitations.any { it.type == IncomingMessageType.ASSISTANT_MESSAGE }
    }

    private suspend fun respondToIncoming(
        events: List<ChatMessageEvent>,
        turn: RecordedTurn,
        chat: ChatPlatformAdapter,
        chatTurn: ChatTurn,
        turnStartedAt: TimeMark,
        inbox: SteeringInbox?,
    ): Boolean {
        val lifecycle = chatTurn.lifecycle
        val respondingInputs = events.toMutableList()
        lifecycle.markProcessing(events.first())
        lifecycle.progress()
        for (index in 1 until events.size) {
            lifecycle.markProcessing(events[index])
        }
        var stopObserved = false

        try {
            val outcome =
                executeAgentTurn(
                    turn.context.conversation.conversationId,
                    turn,
                    chat,
                    chatTurn,
                    turnStartedAt,
                    stopRequested = { stopObserved || inbox?.stopRequested() == true },
                ) { currentTurn ->
                    val input = inbox?.drain() ?: SteeringInput.Messages(emptyList())
                    if (input == SteeringInput.StopRequested) {
                        stopObserved = true
                        return@executeAgentTurn null
                    }
                    input as SteeringInput.Messages
                    val pending = input.events
                    if (pending.isEmpty()) null
                    else {
                        val (recorded, files) =
                            prepareMessages(
                                pending.map { it.message },
                                chat,
                                turn.context.conversation.conversationId,
                            )
                        val updated = sessions.appendIncomingMessages(currentTurn, recorded, files)
                        respondingInputs += pending
                        pending.forEach { lifecycle.markProcessing(it) }
                        log.info(
                            "{} steered turn={} messages={}",
                            turn.context.conversation.conversationId.lockKey(),
                            turn.context.turnId,
                            pending.map { it.message.id },
                        )
                        updated
                    }
                }
            if (outcome == TurnOutcome.COMPLETED) {
                respondingInputs.forEach { lifecycle.markCompleted(it) }
            } else {
                respondingInputs.forEach { lifecycle.markFailed(it) }
            }
            return outcome == TurnOutcome.STOPPED
        } catch (error: CancellationException) {
            respondingInputs.forEach { lifecycle.markFailed(it) }
            throw error
        } catch (error: Exception) {
            respondingInputs.forEach { lifecycle.markFailed(it) }
            throw error
        }
    }

    private suspend fun executeAgentTurn(
        conversationId: ConversationId,
        turn: RecordedTurn,
        chat: ChatPlatformAdapter,
        chatTurn: ChatTurn,
        turnStartedAt: TimeMark,
        stopRequested: () -> Boolean = { false },
        steer: suspend (RecordedTurn) -> RecordedTurn? = { null },
    ): TurnOutcome {
        var currentTurn = turn
        val shouldStop = stopRequested
        val agentResult =
            try {
                agent.execute(
                    turn,
                    chat,
                    chatTurn,
                    object : AgentSteering {
                        override fun stopRequested(): Boolean = shouldStop()

                        override suspend fun drain(): RecordedTurn? =
                            steer(currentTurn)?.also { currentTurn = it }
                    },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.warn(
                    "{} failed to generate reply for message id={}: {}",
                    conversationId.lockKey(),
                    currentTurn.context.lastMessageId,
                    error.message,
                    error,
                )
                sessions.markMessagesSkipped(
                    conversationId = conversationId,
                    messageIds = currentTurn.messages.map { it.id },
                    reason = AGENT_FAILURE_REASON,
                )
                runCatching { chatTurn.delivery.deliverRuntimeFailure(error) }
                return TurnOutcome.FAILED
            }

        return when (agentResult) {
            is TurnExecutionResult.Stopped -> {
                log.info("{} turn={} stopped", conversationId.lockKey(), turn.context.turnId)
                sessions.markMessagesSkipped(
                    conversationId,
                    currentTurn.messages.map { it.id },
                    USER_STOPPED_REASON,
                    inputTokensConsumed = agentResult.stats.usage.inputTokenCount,
                    outputTokensConsumed = agentResult.stats.usage.outputTokenCount,
                )
                TurnOutcome.STOPPED
            }
            is TurnExecutionResult.Completed -> {
                deliverCompletedTurn(
                    conversationId,
                    currentTurn,
                    chatTurn.delivery,
                    turnStartedAt,
                    agentResult,
                )
                TurnOutcome.COMPLETED
            }
        }
    }

    private suspend fun deliverCompletedTurn(
        conversationId: ConversationId,
        turn: RecordedTurn,
        delivery: ResponseDelivery,
        turnStartedAt: TimeMark,
        agentResult: TurnExecutionResult.Completed,
    ) {
        val agentReply = agentResult.response
        val replyMessageId =
            try {
                delivery.deliver(
                    agentReply,
                    ResponseMetadata.Turn(
                        TurnStats(
                            profileName = agentResult.stats.profileName,
                            executionTimeSeconds = turnStartedAt.elapsedNow().inWholeSeconds,
                            toolCallCount = agentResult.stats.usage.toolCallCount,
                            inputTokenCount = agentResult.stats.usage.inputTokenCount,
                            outputTokenCount = agentResult.stats.usage.outputTokenCount,
                        )
                    ),
                )
            } finally {
                agentReply.deleteAttachments()
            }

        sessions.recordAssistantReply(
            conversationId = conversationId,
            text = agentReply.text,
            replyId = replyMessageId.messageId,
            createdAtMs = replyMessageId.timestamp,
            originalMessageIds = turn.messages.map { it.id },
            inputTokensConsumed = agentResult.stats.usage.inputTokenCount,
            outputTokensConsumed = agentResult.stats.usage.outputTokenCount,
        )
    }

    private suspend fun prepareMessages(
        messages: List<IncomingMessage>,
        chat: ChatPlatformAdapter,
        conversationId: ConversationId,
    ): Pair<List<SessionMessage>, List<IncomingChatFile>> {
        val attachedFiles = mutableListOf<IncomingChatFile>()
        val recorded = messages.map { message ->
            val files = chat.ingestFiles(conversationId, message.files.take(MAX_INCOMING_FILES))
            attachedFiles += files
            SessionMessage(
                id = message.id,
                role = SessionMessageRole.USER,
                author = message.sender,
                text = message.text,
                fileIds = files.map { it.id },
                createdAtMs = message.createdAtMs,
                explicitMention = message.type == IncomingMessageType.EXPLICIT_MENTION,
                explicitSkillInvocation =
                    detectUserSkillInvocation(message.text, skills.catalog())?.let {
                        ExplicitSkillInvocation(it.skill.name)
                    },
            )
        }
        return recorded to attachedFiles
    }

    private fun automationMessage(automation: Automation, startedAtMs: Long): SessionMessage =
        SessionMessage(
            id = "automation_${automation.uid}_$startedAtMs",
            role = SessionMessageRole.USER,
            author =
                MessageAuthor(
                    username = "automation-${automation.uid}",
                    fullName = automation.name,
                ),
            text = automation.instructions,
            createdAtMs = startedAtMs,
            explicitSkillInvocation =
                detectUserSkillInvocation(automation.instructions, skills.catalog())?.let {
                    ExplicitSkillInvocation(it.skill.name)
                },
        )

    private enum class TurnOutcome {
        COMPLETED,
        FAILED,
        STOPPED,
    }

    companion object {
        private const val MAX_INCOMING_FILES = 5
        private const val AGENT_FAILURE_REASON = "AGENT_FAILURE"
        private const val USER_STOPPED_REASON = "USER_STOPPED"
        private val log = Loggers.TURN_EXECUTOR
    }
}

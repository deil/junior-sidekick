package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.application.agent.AgentInbox
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.skills.SkillsCatalog
import com.github.uncomplexco.sidekick.application.agent.skills.detectUserSkillInvocation
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.sourceScope
import com.github.uncomplexco.sidekick.application.context.ProjectConfigurationException
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ExplicitSkillInvocation
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.stats.TurnStats
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.ports.InboxItem
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.springframework.stereotype.Component

@Component
class TurnCoordinator(
    private val sessions: SessionManager,
    private val participation: TurnParticipation,
    private val agent: AgentTurnExecutor,
    private val skills: SkillsCatalog,
    private val turnFactory: TurnFactory,
) {
    suspend fun runIncoming(
        conversationId: ConversationId,
        items: List<InboxItem>,
        platform: ChatPlatform,
        inbox: Inbox? = null,
    ) {
        val events = items.mapNotNull(::decodeChatMessage)
        val firstValidEvent = events.firstOrNull() ?: return
        val output = turnFactory.interactive(platform, firstValidEvent)

        try {
            val stopped =
                try {
                    output.lifecycle.begin()
                    processIncoming(conversationId, events, output, inbox)
                } finally {
                    output.lifecycle.end()
                }
            if (stopped) recordStoppedAck(conversationId, output.delivery)
        } catch (error: ProjectConfigurationException) {
            log.warn("Turn rejected: {}", error.message, error)
            output.delivery.deliverRuntimeFailure(error)
        }
    }

    private fun decodeChatMessage(item: InboxItem): ChatMessageEvent? {
        if (item.type != ChatMessageEvent.INBOX_TYPE) {
            log.warn("Skipping unsupported inbox item id={} type={}", item.id, item.type)
            return null
        }

        return try {
            Json.decodeFromJsonElement(ChatMessageEvent.serializer(), item.payload)
        } catch (_: SerializationException) {
            log.warn("Skipping malformed inbox item id={} type={}", item.id, item.type)
            null
        }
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
            originalMessageIds = emptySet(),
            inputTokensConsumed = 0,
            outputTokensConsumed = 0,
        )
    }

    private suspend fun processIncoming(
        conversationId: ConversationId,
        events: List<ChatMessageEvent>,
        output: OutputChannel,
        inbox: Inbox?,
    ): Boolean {
        val turnStartedAt = TimeSource.Monotonic.markNow()
        val first = events.first()
        val messages = events.map { it.message }
        val adapter = checkNotNull(output.adapter)
        val project = sessions.resolveProjectContext(conversationId)
        val (input, attachedFiles) = prepareMessages(messages, output, conversationId)

        sessions.compactIfNeeded(conversationId) { hook ->
            when (hook) {
                SessionContextCompactor.CompactionHook.PreCompaction ->
                    output.lifecycle.progress("Compacting conversation...")
                SessionContextCompactor.CompactionHook.PostCompaction -> output.lifecycle.progress()
            }
        }

        val context =
            sessions.recordIncomingMessages(
                conversationId = conversationId,
                seedHistory = shouldSeedHistory(first, messages),
                historyLoader = { adapter.loadHistory(first, it) },
                messages = input,
                files = attachedFiles,
                project = project,
                chatSource = first.sourceScope(adapter.platform),
            )
        val participationDecision =
            participation.decide(
                TurnParticipationInput(
                    messages = messages,
                    conversation = context.conversation,
                )
            )

        return when (participationDecision) {
            is TurnParticipationDecision.Respond ->
                respondToIncoming(events, context, input, output, turnStartedAt, inbox)

            is TurnParticipationDecision.Skip -> {
                val messageIds = input.mapTo(mutableSetOf()) { it.id }
                log.debug(
                    "Skipping reply for message ids={}: {} {}",
                    messageIds,
                    participationDecision.reason,
                    participationDecision.detail,
                )
                sessions.markMessagesSkipped(
                    conversationId = conversationId,
                    messageIds = messageIds,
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
        context: TurnContext,
        input: List<SessionMessage>,
        output: OutputChannel,
        turnStartedAt: TimeMark,
        inbox: Inbox?,
    ): Boolean {
        val lifecycle = output.lifecycle
        val respondingInputs = events.toMutableList()
        lifecycle.markProcessing(events.first())
        lifecycle.progress()
        for (index in 1 until events.size) {
            lifecycle.markProcessing(events[index])
        }
        try {
            val outcome =
                executeAgentTurn(context, input, output, turnStartedAt, inbox, respondingInputs)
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

    suspend fun executeAgentTurn(
        context: TurnContext,
        input: List<SessionMessage>,
        output: OutputChannel,
        turnStartedAt: TimeMark,
        inbox: Inbox? = null,
        respondingInputs: MutableList<ChatMessageEvent> = mutableListOf(),
    ): TurnOutcome {
        val conversationId = context.conversation.conversationId
        val sessionUid = conversationId.lockKey()
        val consumedMessageIds = input.mapTo(mutableSetOf()) { it.id }
        var latestMessageTimestamp = input.maxOf { it.createdAtMs }
        val agentInbox =
            object : AgentInbox {
                override fun stopRequested(): Boolean = inbox?.stopRequested(sessionUid) == true

                override suspend fun drain(): List<SessionMessage> {
                    val pending = inbox?.drain(sessionUid).orEmpty().mapNotNull(::decodeChatMessage)
                    if (pending.isEmpty()) return emptyList()

                    val (recorded, files) =
                        prepareMessages(pending.map { it.message }, output, conversationId)
                    context.sessionFiles =
                        sessions.appendIncomingMessages(conversationId, recorded, files)
                    val delta = recorded.filter { consumedMessageIds.add(it.id) }
                    for (message in delta) {
                        if (message.createdAtMs >= latestMessageTimestamp) {
                            latestMessageTimestamp = message.createdAtMs
                            context.lastMessageId = message.id
                        }
                    }

                    respondingInputs += pending
                    pending.forEach { output.lifecycle.markProcessing(it) }
                    log.info(
                        "{} steered turn={} messages={}",
                        sessionUid,
                        context.turnId,
                        pending.map { it.message.id },
                    )
                    return delta
                }
            }

        val agentResult =
            try {
                agent.execute(context, input, output, agentInbox)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.warn(
                    "{} failed to generate reply for message id={}: {}",
                    sessionUid,
                    context.lastMessageId,
                    error.message,
                    error,
                )
                sessions.markMessagesSkipped(
                    conversationId = conversationId,
                    messageIds = consumedMessageIds,
                    reason = AGENT_FAILURE_REASON,
                )
                runCatching { output.delivery.deliverRuntimeFailure(error) }
                return TurnOutcome.FAILED
            }

        return when (agentResult) {
            is TurnExecutionResult.Stopped -> {
                log.info("{} turn={} stopped", sessionUid, context.turnId)
                sessions.markMessagesSkipped(
                    conversationId,
                    consumedMessageIds,
                    USER_STOPPED_REASON,
                    inputTokensConsumed = agentResult.stats.usage.inputTokenCount,
                    outputTokensConsumed = agentResult.stats.usage.outputTokenCount,
                )
                TurnOutcome.STOPPED
            }
            is TurnExecutionResult.Completed -> {
                deliverCompletedTurn(
                    conversationId,
                    consumedMessageIds,
                    output.delivery,
                    turnStartedAt,
                    agentResult,
                )
                TurnOutcome.COMPLETED
            }
        }
    }

    private suspend fun deliverCompletedTurn(
        conversationId: ConversationId,
        consumedMessageIds: Set<String>,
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
            originalMessageIds = consumedMessageIds,
            inputTokensConsumed = agentResult.stats.usage.inputTokenCount,
            outputTokensConsumed = agentResult.stats.usage.outputTokenCount,
        )
    }

    private suspend fun prepareMessages(
        messages: List<IncomingMessage>,
        output: OutputChannel,
        conversationId: ConversationId,
    ): Pair<List<SessionMessage>, List<IncomingChatFile>> {
        val adapter = checkNotNull(output.adapter)
        val attachedFiles = mutableListOf<IncomingChatFile>()
        val recorded = messages.map { message ->
            val files = adapter.ingestFiles(conversationId, message.files.take(MAX_INCOMING_FILES))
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

    enum class TurnOutcome {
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

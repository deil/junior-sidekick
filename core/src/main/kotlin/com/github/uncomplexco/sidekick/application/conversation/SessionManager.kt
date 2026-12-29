package com.github.uncomplexco.sidekick.application.conversation

import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPathsFactory
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.context.ProjectContext
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.ConversationHistory
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import org.springframework.stereotype.Component

@Component
class SessionManager(
    private val store: ConversationStateStore,
    private val virtualPathsFactory: VirtualPathsFactory,
    private val contextCompactor: SessionContextCompactor,
    private val projectContexts: ProjectContexts,
) {
    fun resolveProjectContext(conversationId: ConversationId): ProjectContext =
        projectContexts.resolve(virtualPathsFactory.forConversation(conversationId).projectRoot)

    suspend fun compactIfNeeded(
        conversationId: ConversationId,
        hooks: (hook: SessionContextCompactor.CompactionHook) -> Unit,
    ) {
        store.withSessionLock(conversationId) {
            val state = store.load(conversationId)
            if (state.messages.isEmpty()) return@withSessionLock

            if (contextCompactor.compactIfNeeded(state, hooks)) {
                store.save(conversationId, state)
            }
        }
    }

    suspend fun recordIncomingMessages(
        conversationId: ConversationId,
        seedHistory: Boolean,
        historyLoader: suspend (ConversationId) -> List<ChatMessage>,
        messages: List<SessionMessage>,
        files: List<IncomingChatFile>,
        project: ProjectContext,
        headless: Boolean = false,
        chatSource: ChatSourceScope? = null,
    ): TurnContext =
        store.withSessionLock(conversationId) {
            val chronologicalMessages = messages.sortedBy { it.createdAtMs }
            val turnId = generateTurnId()
            val state = loadOrSeedState(conversationId, seedHistory, historyLoader)
            upsertFiles(state.files, files.map { it.toSessionFileRef() })
            chronologicalMessages.forEach { upsertMessage(state.messages, it) }
            store.save(conversationId, state)

            val virtualPaths = virtualPathsFactory.forConversation(conversationId)
            val conversation =
                ConversationContext(
                    conversationId = conversationId,
                    virtualPaths = virtualPaths,
                    project = project,
                    history =
                        ConversationHistory(
                            compactions = state.compactions,
                            messages = filterOutRecentMessages(state.messages, messages),
                            hasKoogMessages = state.koogMessages.isNotEmpty(),
                        ),
                )

            TurnContext(
                conversation = conversation,
                turnId = turnId,
                lastMessageId = chronologicalMessages.last().id,
                sessionFiles = state.files,
                aiModelProfile = state.aiModel,
                headless = headless,
                chatSource = chatSource,
            )
        }

    suspend fun appendIncomingMessages(
        conversationId: ConversationId,
        messages: List<SessionMessage>,
        files: List<IncomingChatFile>,
    ): List<SessionFileRef> =
        store.withSessionLock(conversationId) {
            val state = store.load(conversationId)
            upsertFiles(state.files, files.map { it.toSessionFileRef() })
            messages.forEach { upsertMessage(state.messages, it) }
            store.save(conversationId, state)

            state.files
        }

    suspend fun markMessagesSkipped(
        conversationId: ConversationId,
        messageIds: Set<String>,
        reason: String,
        inputTokensConsumed: Long = 0,
        outputTokensConsumed: Long = 0,
    ) =
        store.withSessionLock(conversationId) {
            val state = store.load(conversationId)
            state.messages
                .filter { it.id in messageIds }
                .forEach {
                    it.replied = false
                    it.skippedReason = reason
                }
            state.stats =
                state.stats.copy(
                    consumedInputTokens = state.stats.consumedInputTokens + inputTokensConsumed,
                    consumedOutputTokens = state.stats.consumedOutputTokens + outputTokensConsumed,
                )
            store.save(conversationId, state)
        }

    suspend fun recordAssistantReply(
        conversationId: ConversationId,
        text: String,
        replyId: String,
        createdAtMs: Long,
        originalMessageIds: Set<String>,
        inputTokensConsumed: Long,
        outputTokensConsumed: Long,
    ) =
        store.withSessionLock(conversationId) {
            val state = store.load(conversationId)

            state.messages.filter { it.id in originalMessageIds }.forEach { it.replied = true }

            upsertMessage(
                state.messages,
                SessionMessage(
                    id = replyId,
                    role = SessionMessageRole.ASSISTANT,
                    text = normalizeMessageText(text),
                    fileIds = emptyList(),
                    createdAtMs = createdAtMs,
                    replied = true,
                ),
            )

            state.stats =
                state.stats.copy(
                    consumedInputTokens = state.stats.consumedInputTokens + inputTokensConsumed,
                    consumedOutputTokens = state.stats.consumedOutputTokens + outputTokensConsumed,
                    lastCompletedAtMs = createdAtMs,
                )

            store.save(conversationId, state)
        }

    private fun upsertMessage(
        messages: MutableList<SessionMessage>,
        message: SessionMessage,
    ) {
        val idx = messages.indexOfFirst { it.id == message.id }
        if (idx >= 0) {
            messages[idx] = message
        } else {
            messages += message
            messages.sortBy { it.createdAtMs }
        }
    }

    private fun upsertFiles(
        files: MutableList<SessionFileRef>,
        newFiles: List<SessionFileRef>,
    ) {
        newFiles.forEach { file ->
            if (files.any { it.id == file.id }) return@forEach
            files += file
        }
    }

    private suspend fun loadOrSeedState(
        conversationId: ConversationId,
        seedHistory: Boolean,
        historyLoader: suspend (ConversationId) -> List<ChatMessage>,
    ): ConversationState {
        val state = store.load(conversationId)
        if (state.messages.isEmpty() && seedHistory) {
            val seededHistory = historyLoader(conversationId)
            seededHistory
                .sortedBy { it.timestamp }
                .map {
                    upsertFiles(state.files, it.files.map { file -> file.toSessionFileRef() })
                    SessionMessage(
                        id = it.id,
                        role = it.role,
                        author = it.author,
                        text = it.text,
                        fileIds = it.files.map { file -> file.id },
                        createdAtMs = it.timestamp,
                    )
                }
                .forEach { state.messages.add(it) }
        }

        return state
    }

    @OptIn(ExperimentalUuidApi::class)
    private fun generateTurnId(prefix: String = "turn") =
        "${prefix}_${System.currentTimeMillis()}_${Uuid.generateV7().toString().replace("-", "").take(TURN_ID_SUFFIX_LENGTH)}"

    private fun normalizeMessageText(text: String): String =
        text.trim().replace(Regex("\\s+"), " ").take(CONTEXT_MAX_MESSAGE_CHARS)

    private fun IncomingChatFile.toSessionFileRef(): SessionFileRef =
        SessionFileRef(
            id = id,
            name = name,
            mimetype = mimetype,
            filetype = filetype,
            displayName = permalink,
            urlPrivateDownload = urlPrivateDownload,
            localPath = localPath!!,
            summary = summary,
        )

    companion object {
        private const val CONTEXT_MAX_MESSAGE_CHARS = 3200
        private const val TURN_ID_SUFFIX_LENGTH = 8
    }
}

fun filterOutRecentMessages(
    messages: List<SessionMessage>,
    recentMessages: List<SessionMessage>,
): List<SessionMessage> = messages.filter { hist -> recentMessages.none { hist.id == it.id } }

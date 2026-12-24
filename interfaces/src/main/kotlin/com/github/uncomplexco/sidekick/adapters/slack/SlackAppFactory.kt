package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatThreadId
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.runtime.SharedContext
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import com.slack.api.bolt.App
import com.slack.api.bolt.AppConfig
import com.slack.api.bolt.handler.BoltEventHandler
import com.slack.api.bolt.middleware.builtin.Assistant
import com.slack.api.methods.response.views.ViewsPublishResponse
import com.slack.api.model.block.HeaderBlock
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.block.SectionBlock
import com.slack.api.model.event.AgentSessionStoppedEvent
import com.slack.api.model.event.AppHomeOpenedEvent
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageChangedEvent
import com.slack.api.model.event.MessageEvent
import com.slack.api.model.event.MessageFileShareEvent
import com.slack.api.model.view.View
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

internal class SlackEventExecutor(
    internal val executorService: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "slack-event-fifo").apply { isDaemon = true }
    }
) : AutoCloseable {
    @Suppress("TooGenericExceptionCaught")
    fun submit(block: suspend () -> Unit) {
        executorService.submit {
            try {
                runBlocking { block() }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                Loggers.SLACK.error("Slack event processing failed", error)
            }
        }
    }

    override fun close() {
        executorService.shutdownNow()
    }
}

internal fun slackStopHandler(
    incomingMessages: IncomingMessageQueue,
    eventDeduper: HandledEventsDeduper,
    eventExecutor: SlackEventExecutor,
): BoltEventHandler<AgentSessionStoppedEvent> = BoltEventHandler { payload, ctx ->
    val event = payload.event
    if (eventDeduper.put(event.channel, event.eventTs)) {
        eventExecutor.submit {
            incomingMessages.requestStop(ChatConversationId(event.channel, event.threadTs))
        }
    }
    ctx.ack()
}

@Configuration
@ConditionalOnProperty(
    prefix = "adapters.chat",
    name = ["platform"],
    havingValue = "slack",
    matchIfMissing = true,
)
@ConditionalOnExpression(
    $$"'${adapters.slack.bot.token:}' != '' and '${adapters.slack.bot.signing-secret:}' != ''"
)
internal class SlackAppFactory {
    @Bean(destroyMethod = "close")
    fun slackEventExecutor(): SlackEventExecutor = SlackEventExecutor()

    @Bean
    fun slackApp(
        agentConfig: AgentConfig,
        slackAdapterConfig: AppConfig,
        sharedContext: SharedContext,
        slackBotProfile: SlackBotProfile,
        eventDeduper: HandledEventsDeduper,
        receiveChatMessage: ReceiveChatMessageUsecase,
        slackFileIngestor: SlackFileIngestor,
        scope: SidekickCoroutineScope,
        incomingMessages: IncomingMessageQueue,
        slackLookups: SlackApiClientImpl,
        renderer: ChatUiRenderer,
        eventExecutor: SlackEventExecutor,
    ): App {
        val app = App(slackAdapterConfig)
        val auth = app.client.authTest { it }
        agentConfig.botUsername = auth.userId
        val userInfo = runBlocking { slackLookups.forClient { app.client }.userInfo(auth.userId) }
        val displayName = userInfo.user?.let(::slackBotDisplayName) ?: auth.user
        slackBotProfile.identity = SlackBotIdentity(displayName, auth.userId, auth.teamId)
        Loggers.SLACK.info(
            "Resolved Slack bot identity displayName={} userId={} botId={} teamId={}",
            displayName,
            auth.userId,
            auth.botId,
            auth.teamId,
        )

        sharedContext.slackClient = app.client()

        app.assistant(
            buildSlackAssistant(
                eventExecutor,
                eventDeduper,
                receiveChatMessage,
                slackFileIngestor,
                scope,
                slackLookups,
                renderer,
            )
        )

        app.event(MessageChangedEvent::class.java) { payload, ctx -> ctx.ack() }

        app.event(
            AgentSessionStoppedEvent::class.java,
            slackStopHandler(incomingMessages, eventDeduper, eventExecutor),
        )

        app.event(AppHomeOpenedEvent::class.java) { payload, ctx ->
            val ack = ctx.ack()

            if (payload.event.tab.equals("home", ignoreCase = true)) {
                async(app) {
                    val view = appHomeView(agentConfig)
                    val response =
                        ctx.client().viewsPublish { req ->
                            req.userId(payload.event.user)
                            req.view(view)
                        }

                    if (!response.isOk) {
                        logAppHomePublishFailure(response, payload.event.user, view)
                    }
                }
            }

            ack
        }

        app.event(AppMentionEvent::class.java) { payload, ctx ->
            val event = payload.event
            Loggers.SLACK.debug("AppMentionEvent in ${event.channel}")
            if (!event.text.isNullOrBlank() && eventDeduper.put(event.channel, event.ts)) {
                eventExecutor.submit {
                    val slackApiClient = slackLookups.forClient { ctx.client() }
                    val conversationId = event.toConversationId()
                    val responseThreadTs = event.threadTs ?: event.ts
                    receiveChatMessage.execute(
                        ReceiveChatMessageUsecase.Command(
                            conversationId,
                            IncomingMessage(
                                id = event.ts,
                                createdAtMs = slackTsToMillis(event.ts),
                                sender = toMessageAuthor(event.user, slackApiClient),
                                text = event.text!!.trim(),
                                type = IncomingMessageType.EXPLICIT_MENTION,
                                files = incomingChatFiles(event.files, event.attachments),
                            ),
                            slackChatPlatformAdapter(
                                ctx = ctx,
                                threadId = ChatThreadId(responseThreadTs, event.threadTs != null),
                                currentMessageTs = event.ts,
                                fileIngestor = slackFileIngestor,
                                scope = scope,
                                slackApiClient = slackApiClient,
                                renderer = renderer,
                            ),
                        )
                    )
                }
            }

            ctx.ack()
        }

        app.event(MessageEvent::class.java) { payload, ctx ->
            val event = payload.event
            val isDm = event.channelType == "im"
            if (
                isDm &&
                    (event.threadTs != null ||
                        event.botId != null ||
                        !isHumanDmSender(event.user, ctx.botUserId))
            ) {
                return@event ctx.ack()
            }

            if (
                !event.text.isNullOrBlank() &&
                    !isBotsOwnMessage(event.botId, ctx) &&
                    (isDm || !containsMention(event.text, ctx.botUserId)) &&
                    eventDeduper.put(event.channel, event.ts)
            ) {
                eventExecutor.submit {
                    val slackApiClient = slackLookups.forClient { ctx.client() }
                    val responseThreadTs = event.threadTs ?: event.ts
                    receiveChatMessage.execute(
                        ReceiveChatMessageUsecase.Command(
                            event.toConversationId(),
                            IncomingMessage(
                                id = event.ts,
                                createdAtMs = slackTsToMillis(event.ts),
                                sender = toMessageAuthor(event.user, slackApiClient),
                                text = event.text.trim(),
                                type =
                                    if (isDm) IncomingMessageType.ASSISTANT_MESSAGE
                                    else IncomingMessageType.PASSIVE_MESSAGE,
                                files = incomingChatFiles(event.files, event.attachments),
                            ),
                            slackChatPlatformAdapter(
                                ctx = ctx,
                                threadId = ChatThreadId(responseThreadTs, event.threadTs != null),
                                currentMessageTs = event.ts,
                                fileIngestor = slackFileIngestor,
                                scope = scope,
                                slackApiClient = slackApiClient,
                                renderer = renderer,
                            ),
                        )
                    )
                }
            }

            ctx.ack()
        }

        app.event(MessageFileShareEvent::class.java) { payload, ctx ->
            val event = payload.event
            val isDm = event.channelType == "im"
            if (
                isDm &&
                    (event.threadTs != null ||
                        event.displayAsBot == true ||
                        !isHumanDmSender(event.user, ctx.botUserId))
            ) {
                return@event ctx.ack()
            }

            Loggers.SLACK.debug("MessageFileShareEvent in ${event.channel}")
            val files = incomingChatFiles(event.files, event.attachments)
            if (eventDeduper.put(event.channel, event.ts)) {
                eventExecutor.submit {
                    val slackApiClient = slackLookups.forClient { ctx.client() }
                    val responseThreadTs = event.threadTs ?: event.ts
                    receiveChatMessage.execute(
                        ReceiveChatMessageUsecase.Command(
                            event.toConversationId(),
                            IncomingMessage(
                                id = event.ts,
                                createdAtMs = slackTsToMillis(event.ts),
                                sender = toMessageAuthor(event.user, slackApiClient),
                                text = event.text.orEmpty().trim(),
                                type =
                                    when {
                                        isDm -> IncomingMessageType.ASSISTANT_MESSAGE
                                        containsMention(event.text, ctx.botUserId) ->
                                            IncomingMessageType.EXPLICIT_MENTION
                                        else -> IncomingMessageType.PASSIVE_MESSAGE
                                    },
                                files = files,
                            ),
                            slackChatPlatformAdapter(
                                ctx = ctx,
                                threadId = ChatThreadId(responseThreadTs, event.threadTs != null),
                                currentMessageTs = event.ts,
                                fileIngestor = slackFileIngestor,
                                scope = scope,
                                slackApiClient = slackApiClient,
                                renderer = renderer,
                            ),
                        )
                    )
                }
            }

            ctx.ack()
        }

        return app
    }
}

private fun isHumanDmSender(user: String?, botUserId: String): Boolean =
    !user.isNullOrBlank() && user != botUserId

internal fun appHomeView(agentConfig: AgentConfig): View =
    View.builder().type("home").blocks(descriptionMarkdownBlocks(agentConfig)).build()

internal fun descriptionMarkdownBlocks(agentConfig: AgentConfig): List<LayoutBlock> {
    val path = agentConfig.workspaceLayout().configDirectoryPath().resolve("DESCRIPTION.md")
    val markdown =
        when {
            Files.isRegularFile(path) -> Files.readString(path).trim()
            else -> "DESCRIPTION.md is not configured."
        }.ifBlank { "DESCRIPTION.md is empty." }

    val content = trimHomeMarkdown(markdown)
    return SlackHomeDescriptionBlocks.fromMarkdown(content).take(SLACK_HOME_MAX_BLOCKS)
}

private fun trimHomeMarkdown(markdown: String): String =
    if (markdown.length > SLACK_HOME_MAX_TOTAL_CHARS) {
        markdown.take(SLACK_HOME_MAX_TOTAL_CHARS - TRUNCATION_NOTICE.length) + TRUNCATION_NOTICE
    } else {
        markdown
    }

private fun logAppHomePublishFailure(
    response: ViewsPublishResponse,
    userId: String,
    view: View,
) {
    val blocks = view.blocks.orEmpty()
    Loggers.SLACK.warn(
        "Slack App Home publish failed: error={} needed={} provided={} response_messages={} response_warnings={} request_id={} user={} block_count={} max_block_text_length={}",
        response.error,
        response.needed,
        response.provided,
        response.responseMetadata?.messages,
        response.responseMetadata?.warnings,
        response.httpResponseHeaders?.get("x-slack-req-id")?.firstOrNull(),
        userId,
        blocks.size,
        blocks.maxOfOrNull { block ->
            when (block) {
                is HeaderBlock -> block.text?.text?.length ?: 0
                is SectionBlock -> block.text?.text?.length ?: 0
                else -> 0
            }
        } ?: 0,
    )
}

private const val SLACK_HOME_MAX_TOTAL_CHARS = 30_000
private const val SLACK_HOME_MAX_BLOCKS = 100
private const val TRUNCATION_NOTICE = "\n\n_DESCRIPTION.md truncated for Slack Home._"

internal fun buildSlackAssistant(
    eventExecutor: SlackEventExecutor,
    deduper: HandledEventsDeduper,
    receiveChatMessage: ReceiveChatMessageUsecase,
    slackFileIngestor: SlackFileIngestor,
    scope: SidekickCoroutineScope,
    slackLookups: SlackApiClientImpl,
    renderer: ChatUiRenderer = ChatUiRenderer(),
): Assistant {
    val assistant = Assistant(eventExecutor.executorService)

    assistant.userMessage { req, ctx ->
        val text = req.event.text
        if (text.isNullOrBlank() || !deduper.put(ctx.channelId, req.event.ts)) return@userMessage

        val conversationId =
            ChatConversationId(channelId = ctx.channelId, threadId = req.event.threadTs)
        val responseThreadTs = req.event.threadTs ?: req.event.ts
        runBlocking {
            val slackApiClient = slackLookups.forClient { ctx.client() }
            receiveChatMessage.execute(
                ReceiveChatMessageUsecase.Command(
                    conversationId,
                    IncomingMessage(
                        id = req.event.ts,
                        createdAtMs = slackTsToMillis(req.event.ts),
                        sender = toMessageAuthor(req.event.user, slackApiClient),
                        text = text.trim(),
                        type = IncomingMessageType.ASSISTANT_MESSAGE,
                        files = emptyList(),
                    ),
                    slackChatPlatformAdapter(
                        ctx = ctx,
                        threadId = ChatThreadId(responseThreadTs, req.event.threadTs != null),
                        currentMessageTs = req.event.ts,
                        fileIngestor = slackFileIngestor,
                        scope = scope,
                        slackApiClient = slackApiClient,
                        renderer = renderer,
                    ),
                )
            )
        }
    }

    assistant.userMessageWithFiles { req, ctx ->
        val text = req.event.text
        if (!deduper.put(ctx.channelId, req.event.ts)) return@userMessageWithFiles

        val conversationId =
            ChatConversationId(channelId = ctx.channelId, threadId = req.event.threadTs)
        val responseThreadTs = req.event.threadTs ?: req.event.ts
        runBlocking {
            val slackApiClient = slackLookups.forClient { ctx.client() }
            receiveChatMessage.execute(
                ReceiveChatMessageUsecase.Command(
                    conversationId,
                    IncomingMessage(
                        id = req.event.ts,
                        createdAtMs = slackTsToMillis(req.event.ts),
                        sender = toMessageAuthor(req.event.user, slackApiClient),
                        text = text.orEmpty().trim(),
                        type = IncomingMessageType.ASSISTANT_MESSAGE,
                        files = incomingChatFiles(req.event.files, req.event.attachments),
                    ),
                    slackChatPlatformAdapter(
                        ctx = ctx,
                        threadId = ChatThreadId(responseThreadTs, req.event.threadTs != null),
                        currentMessageTs = req.event.ts,
                        fileIngestor = slackFileIngestor,
                        scope = scope,
                        slackApiClient = slackApiClient,
                        renderer = renderer,
                    ),
                )
            )
        }
    }

    return assistant
}

internal fun async(
    app: App,
    block: suspend () -> Unit,
) {
    app.executorService().submit { runBlocking { block() } }
}

internal fun AppMentionEvent.toConversationId(): ChatConversationId =
    ChatConversationId(channel, threadTs)

internal fun MessageEvent.toConversationId(): ChatConversationId =
    ChatConversationId(channel, threadTs)

internal fun MessageFileShareEvent.toConversationId(): ChatConversationId =
    ChatConversationId(channel, threadTs)

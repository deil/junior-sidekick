package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.chat.DefaultTurnFactory
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.slack.api.RequestConfigurator
import com.slack.api.methods.MethodsClient
import com.slack.api.methods.request.agents.sessions.AgentsSessionsSetStatusRequest
import com.slack.api.methods.request.chat.ChatPostMessageRequest
import com.slack.api.methods.request.chat.ChatUpdateRequest
import com.slack.api.methods.request.conversations.ConversationsInfoRequest
import com.slack.api.methods.request.conversations.ConversationsRepliesRequest
import com.slack.api.methods.request.reactions.ReactionsAddRequest
import com.slack.api.methods.request.reactions.ReactionsRemoveRequest
import com.slack.api.methods.request.users.UsersInfoRequest
import com.slack.api.methods.request.views.ViewsPublishRequest
import com.slack.api.methods.response.agents.sessions.AgentsSessionsSetStatusResponse
import com.slack.api.methods.response.auth.AuthTestResponse
import com.slack.api.methods.response.chat.ChatPostMessageResponse
import com.slack.api.methods.response.chat.ChatUpdateResponse
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import com.slack.api.methods.response.conversations.ConversationsRepliesResponse
import com.slack.api.methods.response.reactions.ReactionsAddResponse
import com.slack.api.methods.response.reactions.ReactionsRemoveResponse
import com.slack.api.methods.response.users.UsersInfoResponse
import com.slack.api.methods.response.views.ViewsPublishResponse
import com.slack.api.model.Conversation
import com.slack.api.model.User
import java.io.IOException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import org.mockito.Mockito.mock

internal fun slackTurnFactoryForOutputTests(
    client: MethodsClient,
    scope: SidekickCoroutineScope,
): TurnFactory {
    val slack =
        SlackPlatformService(
            client,
            SlackApiClientImpl(),
            mock(SlackFileIngestor::class.java),
            "USIDEKICK",
            "B123",
        )

    return DefaultTurnFactory(
        ChatPlatformAdapterFactory(listOf(slack)),
        scope,
        ChatUiRenderer(),
        slackClient = client,
    )
}

/** Slack API edge double. Processing expires after an hour; replies do not clear it. */
internal class SlackActivityApi(private val now: () -> Long) {
    private val statuses = mutableMapOf<Pair<String, String>, Activity>()
    private val statusCalls = mutableListOf<StatusCall>()
    private val acceptedStatuses = mutableListOf<StatusCall>()
    private val reactionCalls = mutableListOf<ReactionCall>()
    private val attemptedPosts = mutableListOf<ChatPostMessageRequest>()
    private val attemptedEdits = mutableListOf<ChatUpdateRequest>()
    private val postedMessages = mutableListOf<ChatPostMessageRequest>()
    private val updatedMessages = mutableListOf<ChatUpdateRequest>()
    private val messages = mutableMapOf<Pair<String, String>, String?>()
    private val channelRequests = mutableListOf<String>()
    private val userRequests = mutableListOf<String>()
    private val threadReplyRequests = mutableListOf<ConversationsRepliesRequest>()
    private val publishedViews = mutableListOf<ViewsPublishRequest>()
    val edits: List<ChatUpdateRequest>
        @Synchronized get() = updatedMessages.toList()

    val replies: List<ChatPostMessageRequest>
        @Synchronized get() = postedMessages.toList()

    val postAttempts: List<ChatPostMessageRequest>
        @Synchronized get() = attemptedPosts.toList()

    val editAttempts: List<ChatUpdateRequest>
        @Synchronized get() = attemptedEdits.toList()

    val calls: List<StatusCall>
        @Synchronized get() = statusCalls.toList()

    val appliedStatuses: List<StatusCall>
        @Synchronized get() = acceptedStatuses.toList()

    val reactions: List<ReactionCall>
        @Synchronized get() = reactionCalls.toList()

    val requestedChannels: List<String>
        @Synchronized get() = channelRequests.toList()

    val requestedUsers: List<String>
        @Synchronized get() = userRequests.toList()

    val requestedThreadReplies: List<Pair<String, String>>
        get() = threadReplyCalls.map { it.channel to it.ts }

    val threadReplyCalls: List<ConversationsRepliesRequest>
        @Synchronized get() = threadReplyRequests.toList()

    val views: List<ViewsPublishRequest>
        @Synchronized get() = publishedViews.toList()

    var userDetails: (String) -> UsersInfoResponse = { userId ->
        UsersInfoResponse().also {
            it.isOk = true
            it.user =
                User().also { user ->
                    user.id = userId
                    user.realName = "User"
                }
        }
    }

    var channelDetails: (String) -> ConversationsInfoResponse = { channelId ->
        ConversationsInfoResponse().also {
            it.isOk = true
            it.channel =
                Conversation().also { channel ->
                    channel.id = channelId
                    channel.isIm = true
                }
        }
    }

    var threadReplies: (ConversationsRepliesRequest) -> ConversationsRepliesResponse = {
        ConversationsRepliesResponse().also {
            it.isOk = true
            it.messages = emptyList()
        }
    }

    @Volatile var beforeStatus: (AgentsSessionsSetStatusRequest) -> Boolean = { true }
    @Volatile var failReplies = false
    var rejectPosts = false
    var rejectEdits = false
    var postError: IOException? = null
    var editError: IOException? = null
    val replied = CompletableDeferred<Unit>()
    val cleared = CompletableDeferred<Unit>()
    val viewPublished = CompletableDeferred<Unit>()

    @Synchronized
    fun visibleStatus(channel: String, thread: String): String? =
        statuses[channel to thread]?.takeIf { now() < it.expiresAt }?.text

    @Synchronized
    fun visibleMessages(channel: String): Map<String, String?> =
        messages.filterKeys { it.first == channel }.mapKeys { it.key.second }

    @Suppress("UNCHECKED_CAST")
    val client =
        Proxy.newProxyInstance(
            MethodsClient::class.java.classLoader,
            arrayOf(MethodsClient::class.java),
        ) { _, method, args ->
            when (method.name) {
                "authTest" ->
                    AuthTestResponse().apply {
                        isOk = true
                        userId = "USIDEKICK"
                        user = "sidekick"
                        teamId = "T123"
                        botId = "B123"
                    }
                "usersInfo" -> {
                    val configure =
                        args!![0] as RequestConfigurator<UsersInfoRequest.UsersInfoRequestBuilder>
                    val request = configure.configure(UsersInfoRequest.builder()).build()
                    recordUserRequest(request.user)
                    userDetails(request.user)
                }
                "conversationsInfo" -> {
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                ConversationsInfoRequest.ConversationsInfoRequestBuilder
                            >
                    val request = configure.configure(ConversationsInfoRequest.builder()).build()
                    recordChannelRequest(request.channel)
                    channelDetails(request.channel)
                }
                "conversationsReplies" -> {
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                ConversationsRepliesRequest.ConversationsRepliesRequestBuilder
                            >
                    val request = configure.configure(ConversationsRepliesRequest.builder()).build()
                    recordThreadReplyRequest(request)
                    threadReplies(request)
                }
                "viewsPublish" -> {
                    val configure =
                        args!![0]
                            as RequestConfigurator<ViewsPublishRequest.ViewsPublishRequestBuilder>
                    val request = configure.configure(ViewsPublishRequest.builder()).build()
                    recordPublishedView(request)
                    viewPublished.complete(Unit)
                    ViewsPublishResponse().also { it.isOk = true }
                }
                "agentsSessionsSetStatus" -> {
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                AgentsSessionsSetStatusRequest.AgentsSessionsSetStatusRequestBuilder
                            >
                    val request =
                        configure.configure(AgentsSessionsSetStatusRequest.builder()).build()
                    recordStatus(request)
                    val accepted = beforeStatus(request)
                    if (accepted) setStatus(request)
                    AgentsSessionsSetStatusResponse().also {
                        it.isOk = accepted
                        if (!accepted) it.error = "temporary_failure"
                    }
                }
                "reactionsAdd" -> {
                    val configure =
                        args!![0]
                            as RequestConfigurator<ReactionsAddRequest.ReactionsAddRequestBuilder>
                    val request = configure.configure(ReactionsAddRequest.builder()).build()
                    recordReaction(
                        ReactionCall(true, request.channel, request.timestamp, request.name)
                    )
                    ReactionsAddResponse().also { it.isOk = true }
                }
                "reactionsRemove" -> {
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                ReactionsRemoveRequest.ReactionsRemoveRequestBuilder
                            >
                    val request = configure.configure(ReactionsRemoveRequest.builder()).build()
                    recordReaction(
                        ReactionCall(false, request.channel, request.timestamp, request.name)
                    )
                    ReactionsRemoveResponse().also { it.isOk = true }
                }
                "chatPostMessage" -> {
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                ChatPostMessageRequest.ChatPostMessageRequestBuilder
                            >
                    val request = configure.configure(ChatPostMessageRequest.builder()).build()
                    post(request)
                }
                "chatUpdate" -> {
                    val configure =
                        args!![0] as RequestConfigurator<ChatUpdateRequest.ChatUpdateRequestBuilder>
                    val request = configure.configure(ChatUpdateRequest.builder()).build()
                    edit(request)
                }
                else -> error("Unexpected Slack API method: ${method.name}")
            }
        } as MethodsClient

    @Synchronized
    private fun recordChannelRequest(channelId: String) {
        channelRequests += channelId
    }

    @Synchronized
    private fun recordUserRequest(userId: String) {
        userRequests += userId
    }

    @Synchronized
    private fun recordThreadReplyRequest(request: ConversationsRepliesRequest) {
        threadReplyRequests += request
    }

    @Synchronized
    private fun recordReaction(call: ReactionCall) {
        reactionCalls += call
    }

    @Synchronized
    private fun recordPublishedView(request: ViewsPublishRequest) {
        publishedViews += request
    }

    @Synchronized
    private fun edit(request: ChatUpdateRequest): ChatUpdateResponse {
        attemptedEdits += request
        editError?.let { throw it }
        if (rejectEdits) return ChatUpdateResponse().apply { error = "temporary_failure" }
        val key = request.channel to request.ts
        if (key !in messages) return ChatUpdateResponse().apply { error = "message_not_found" }

        updatedMessages += request
        messages[key] = request.text
        return ChatUpdateResponse().apply {
            isOk = true
            ts = request.ts
        }
    }

    @Synchronized
    private fun post(request: ChatPostMessageRequest): ChatPostMessageResponse {
        attemptedPosts += request
        postError?.let { throw it }
        check(!failReplies) { "Reply failed" }
        if (rejectPosts) return ChatPostMessageResponse().apply { error = "temporary_failure" }

        postedMessages += request
        val timestamp = "${1700000000L + postedMessages.size}.000"
        messages[request.channel to timestamp] = request.text
        replied.complete(Unit)
        return ChatPostMessageResponse().apply {
            isOk = true
            ts = timestamp
        }
    }

    @Synchronized
    private fun recordStatus(request: AgentsSessionsSetStatusRequest) {
        statusCalls += StatusCall(now(), request)
    }

    @Synchronized
    private fun setStatus(request: AgentsSessionsSetStatusRequest) {
        acceptedStatuses += StatusCall(now(), request)
        val key = request.channelId to request.threadTs
        if (request.status == "active") {
            statuses.remove(key)
            cleared.complete(Unit)
        } else {
            statuses[key] = Activity(request.status, now() + 3_600_000)
        }
    }

    private data class Activity(val text: String, val expiresAt: Long)

    data class StatusCall(val time: Long, val request: AgentsSessionsSetStatusRequest)

    data class ReactionCall(val add: Boolean, val channel: String, val ts: String, val name: String)
}

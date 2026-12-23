package com.github.uncomplexco.sidekick.adapters.slack

import com.slack.api.RequestConfigurator
import com.slack.api.methods.MethodsClient
import com.slack.api.methods.request.agents.sessions.AgentsSessionsSetStatusRequest
import com.slack.api.methods.request.chat.ChatPostMessageRequest
import com.slack.api.methods.request.chat.ChatUpdateRequest
import com.slack.api.methods.request.conversations.ConversationsInfoRequest
import com.slack.api.methods.request.conversations.ConversationsRepliesRequest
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
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred

/** Slack API edge double. Processing expires after an hour; replies do not clear it. */
internal class SlackActivityApi(private val now: () -> Long) {
    private val statuses = mutableMapOf<Pair<String, String>, Activity>()
    private val statusCalls = mutableListOf<StatusCall>()
    private val postedMessages = mutableListOf<ChatPostMessageRequest>()
    private val updatedMessages = mutableListOf<ChatUpdateRequest>()
    private val channelRequests = mutableListOf<String>()
    private val userRequests = mutableListOf<String>()
    private val threadReplyRequests = mutableListOf<Pair<String, String>>()
    private val publishedViews = mutableListOf<ViewsPublishRequest>()
    val edits: List<ChatUpdateRequest>
        @Synchronized get() = updatedMessages.toList()

    val replies: List<ChatPostMessageRequest>
        @Synchronized get() = postedMessages.toList()

    val calls: List<StatusCall>
        @Synchronized get() = statusCalls.toList()

    val requestedChannels: List<String>
        @Synchronized get() = channelRequests.toList()

    val requestedUsers: List<String>
        @Synchronized get() = userRequests.toList()

    val requestedThreadReplies: List<Pair<String, String>>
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
    var postError: java.io.IOException? = null
    var editError: java.io.IOException? = null
    val replied = CompletableDeferred<Unit>()
    val cleared = CompletableDeferred<Unit>()
    val viewPublished = CompletableDeferred<Unit>()

    @Synchronized
    fun visibleStatus(channel: String, thread: String): String? =
        statuses[channel to thread]?.takeIf { now() < it.expiresAt }?.text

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
                    recordThreadReplyRequest(request.channel, request.ts)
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
                "reactionsAdd" -> ReactionsAddResponse().also { it.isOk = true }
                "reactionsRemove" -> ReactionsRemoveResponse().also { it.isOk = true }
                "chatPostMessage" -> {
                    postError?.let { throw it }
                    check(!failReplies) { "Reply failed" }
                    val configure =
                        args!![0]
                            as
                            RequestConfigurator<
                                ChatPostMessageRequest.ChatPostMessageRequestBuilder
                            >
                    val request = configure.configure(ChatPostMessageRequest.builder()).build()
                    recordReply(request)
                    replied.complete(Unit)
                    ChatPostMessageResponse().also {
                        it.isOk = !rejectPosts
                        if (rejectPosts) it.error = "temporary_failure"
                        it.ts = "${1700000000L + replies.size}.000"
                    }
                }
                "chatUpdate" -> {
                    editError?.let { throw it }
                    val configure =
                        args!![0] as RequestConfigurator<ChatUpdateRequest.ChatUpdateRequestBuilder>
                    val request = configure.configure(ChatUpdateRequest.builder()).build()
                    recordEdit(request)
                    ChatUpdateResponse().also {
                        it.isOk = !rejectEdits
                        if (rejectEdits) it.error = "temporary_failure"
                        it.ts = request.ts
                    }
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
    private fun recordThreadReplyRequest(channelId: String, ts: String) {
        threadReplyRequests += channelId to ts
    }

    @Synchronized
    private fun recordPublishedView(request: ViewsPublishRequest) {
        publishedViews += request
    }

    @Synchronized
    private fun recordEdit(request: ChatUpdateRequest) {
        updatedMessages += request
    }

    @Synchronized
    private fun recordReply(request: ChatPostMessageRequest) {
        postedMessages += request
    }

    @Synchronized
    private fun recordStatus(request: AgentsSessionsSetStatusRequest) {
        statusCalls += StatusCall(now(), request)
    }

    @Synchronized
    private fun setStatus(request: AgentsSessionsSetStatusRequest) {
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
}

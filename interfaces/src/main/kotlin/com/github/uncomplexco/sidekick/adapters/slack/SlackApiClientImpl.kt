package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.chat.SlackChannelInfoResponse
import com.github.uncomplexco.sidekick.application.chat.SlackUserInfoResponse
import com.github.uncomplexco.sidekick.application.chat.SlackUserProfile
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.methods.MethodsClient
import com.slack.api.methods.SlackApiException
import com.slack.api.methods.SlackApiTextResponse
import com.slack.api.model.Conversation
import com.slack.api.model.User
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.resilience.annotation.EnableResilientMethods
import org.springframework.resilience.annotation.Retryable

private val transientSlackErrors =
    setOf("internal_error", "service_unavailable", "external_channel_migrating")

@Target(AnnotationTarget.FUNCTION)
@Retryable(
    includes = [TransientSlackException::class],
    maxRetries = 2,
    delay = 200,
    jitter = 25,
    multiplier = 2.0,
)
private annotation class RetrySlackLookup

@Configuration(proxyBeanMethods = false)
@EnableResilientMethods
internal class SlackApiClientConfiguration {
    @Bean fun slackApiClient() = SlackApiClientImpl()
}

internal open class SlackApiClientImpl {
    @RetrySlackLookup
    @Throws(IOException::class, SlackApiException::class)
    open fun userInfo(client: MethodsClient, userId: String): SlackUserInfoResponse {
        val response = callSlack("users.info", userId) { client.usersInfo { it.user(userId) } }
        return SlackUserInfoResponse(
            user = response.user?.takeIf { response.isOk }?.toSlackUserProfile(),
            error = response.error,
            ok = response.isOk,
        )
    }

    @RetrySlackLookup
    @Throws(IOException::class, SlackApiException::class)
    open fun channelInfo(client: MethodsClient, channelId: String): SlackChannelInfoResponse {
        val response =
            callSlack("conversations.info", channelId) {
                client.conversationsInfo { it.channel(channelId) }
            }
        return SlackChannelInfoResponse(
            channel = response.channel?.takeIf { response.isOk }?.toChatChannelDetails(),
            error = response.error,
            ok = response.isOk,
        )
    }

    private inline fun <R : SlackApiTextResponse> callSlack(
        method: String,
        id: String,
        call: () -> R,
    ): R {
        Loggers.SLACK.info("Calling Slack {} id={}", method, id)
        val response =
            try {
                call()
            } catch (error: SlackApiException) {
                val status = error.response.code
                val code = error.error?.error
                val transient = status in 500..599 && code != "ratelimited"
                val reason = listOfNotNull("HTTP $status", code).joinToString(" ")
                logSlackLookupFailure(
                    method,
                    id,
                    reason,
                    transient,
                    error.response.header("Retry-After"),
                    error,
                )
                if (transient) throw TransientSlackException(cause = error)
                throw error
            } catch (error: IOException) {
                val transient =
                    error is SocketException ||
                        error is SocketTimeoutException ||
                        error is UnknownHostException ||
                        error is EOFException
                logSlackLookupFailure(
                    method,
                    id,
                    error.javaClass.simpleName,
                    transient,
                    cause = error,
                )
                if (transient) throw TransientSlackException(cause = error)
                throw error
            }

        if (!response.isOk) {
            val code = response.error
            val transient = code in transientSlackErrors
            val retryAfter =
                response.httpResponseHeaders
                    ?.entries
                    ?.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                    ?.value
                    ?.firstOrNull()
            logSlackLookupFailure(method, id, code ?: "unknown_error", transient, retryAfter)
            if (transient) throw TransientSlackException(code = code)
        }
        return response
    }
}

internal fun SlackApiClientImpl.forClient(client: () -> MethodsClient): SlackApiClient {
    val retrying = this
    return object : SlackApiClient {
        override suspend fun userInfo(userId: String): SlackUserInfoResponse =
            lookup({ SlackUserInfoResponse(error = it, ok = false) }) {
                retrying.userInfo(client(), userId)
            }

        override suspend fun channelInfo(channelId: String): SlackChannelInfoResponse =
            lookup({ SlackChannelInfoResponse(error = it, ok = false) }) {
                retrying.channelInfo(client(), channelId)
            }
    }
}

private suspend fun <T> lookup(rejected: (String?) -> T, call: () -> T): T =
    try {
        runInterruptible(Dispatchers.IO) {
            try {
                call()
            } catch (error: TransientSlackException) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                when (val cause = error.cause) {
                    is SlackApiException -> throw IOException(cause.message)
                    is IOException -> throw cause
                    else -> rejected(error.code)
                }
            } catch (error: SlackApiException) {
                throw IOException(error.message)
            }
        }
    } finally {
        currentCoroutineContext().ensureActive()
    }

private fun logSlackLookupFailure(
    method: String,
    id: String,
    reason: String,
    transient: Boolean,
    retryAfter: String? = null,
    cause: Throwable? = null,
) {
    val failure = if (transient) "transient failure" else "failed"
    val retryHint = retryAfter?.let { " retryAfter=$it" }.orEmpty()
    if (cause == null) {
        Loggers.SLACK.warn("Slack {} {} id={}: {}{}", method, failure, id, reason, retryHint)
    } else {
        Loggers.SLACK.warn("Slack {} {} id={}: {}{}", method, failure, id, reason, retryHint, cause)
    }
}

private fun User.toSlackUserProfile() =
    SlackUserProfile(
        id = id,
        username = name,
        displayName = profile?.displayName,
        normalizedDisplayName = profile?.displayNameNormalized,
        realName = realName,
        profileRealName = profile?.realName,
        normalizedRealName = profile?.realNameNormalized,
        email = profile?.email,
        workspaceId = teamId,
        isBot = isBot,
        isGuest =
            when {
                isRestricted == true || isUltraRestricted == true -> true
                isRestricted == false && isUltraRestricted == false -> false
                else -> null
            },
    )

private fun Conversation.toChatChannelDetails() =
    ChatChannelDetails(
        visibility =
            when {
                isIm || isMpim -> ChannelVisibility.DIRECT_MESSAGE
                isPrivate -> ChannelVisibility.PRIVATE
                else -> ChannelVisibility.PUBLIC
            },
        kind =
            when {
                isIm -> ChannelKind.DM
                isMpim -> ChannelKind.GROUP_DM
                else -> ChannelKind.CHANNEL
            },
        isShared = isShared,
        workspaceId = contextTeamId?.takeIf { it.isNotBlank() },
        name = name?.takeIf { it.isNotBlank() },
    )

private class TransientSlackException(
    val code: String? = null,
    cause: Throwable? = null,
) : RuntimeException(code ?: cause?.message, cause)

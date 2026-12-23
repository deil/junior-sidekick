package com.github.uncomplexco.sidekick.application.chat

interface SlackApiClient {
    suspend fun userInfo(userId: String): SlackUserInfoResponse

    suspend fun channelInfo(channelId: String): SlackChannelInfoResponse
}

data class SlackUserInfoResponse(
    val user: SlackUserProfile? = null,
    val error: String? = null,
    val ok: Boolean = true,
)

data class SlackChannelInfoResponse(
    val channel: ChatChannelDetails? = null,
    val error: String? = null,
    val ok: Boolean = true,
)

data class SlackUserProfile(
    val id: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val normalizedDisplayName: String? = null,
    val realName: String? = null,
    val profileRealName: String? = null,
    val normalizedRealName: String? = null,
    val email: String? = null,
    val workspaceId: String? = null,
    val isBot: Boolean = false,
    val isGuest: Boolean? = null,
)

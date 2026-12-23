package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.SlackUserProfile
import org.springframework.stereotype.Component

data class SlackBotIdentity(val displayName: String, val userId: String, val teamId: String)

internal fun slackBotDisplayName(user: SlackUserProfile): String? =
    user.displayName?.takeIf { it.isNotBlank() }
        ?: user.profileRealName?.takeIf { it.isNotBlank() }
        ?: user.realName?.takeIf { it.isNotBlank() }
        ?: user.username

/** Identity resolved by the Slack adapter at startup, without exposing Slack credentials. */
@Component
class SlackBotProfile {
    var identity: SlackBotIdentity? = null
}

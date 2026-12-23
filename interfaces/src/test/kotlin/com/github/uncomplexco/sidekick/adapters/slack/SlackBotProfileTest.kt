package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.SlackUserProfile
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class SlackBotProfileTest {
    @Test
    fun `preserves punctuation in the bot's Slack display name`() {
        val user = SlackUserProfile(username = "juniorsidekick", displayName = "junior-sidekick")

        assertEquals("junior-sidekick", slackBotDisplayName(user))
    }

    @Test
    fun `uses the bot profile name when display name is empty instead of the normalized username`() {
        val user =
            SlackUserProfile(
                username = "juniorsidekick",
                realName = "Slack account name",
                displayName = "",
                profileRealName = "junior-sidekick",
            )

        assertEquals("junior-sidekick", slackBotDisplayName(user))
    }

    @Test
    fun `uses username when no display name is set`() {
        val user = SlackUserProfile(username = "juniper", displayName = "")

        assertEquals("juniper", slackBotDisplayName(user))
    }
}

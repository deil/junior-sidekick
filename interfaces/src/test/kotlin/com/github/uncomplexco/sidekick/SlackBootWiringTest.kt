package com.github.uncomplexco.sidekick

import com.github.uncomplexco.sidekick.adapters.slack.SlackActivityApi
import com.github.uncomplexco.sidekick.adapters.slack.SlackBotIdentity
import com.github.uncomplexco.sidekick.adapters.slack.SlackBotProfile
import com.github.uncomplexco.sidekick.adapters.spring.AutomationsScheduler
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.slack.api.Slack
import com.slack.api.bolt.AppConfig
import com.slack.api.methods.response.users.UsersInfoResponse
import com.slack.api.model.User
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

@SpringBootTest(
    classes = [SlackBootTestApplication::class],
    properties =
        [
            "adapters.slack.bot.token=xoxb-test",
            "adapters.slack.bot.signing-secret=test",
        ],
)
class SlackBootWiringTest {
    @Autowired lateinit var profile: SlackBotProfile
    @Autowired lateinit var context: ApplicationContext
    @Autowired internal lateinit var slack: SlackActivityApi
    @Autowired lateinit var adapters: List<ChatPlatformAdapter>

    @Test
    fun `Slack credentials enable the automation scheduler`() {
        assertEquals(1, context.getBeansOfType(AutomationsScheduler::class.java).size)
    }

    @Test
    fun `Slack startup resolves bot identity after a transient user lookup failure`() {
        assertEquals(SlackBotIdentity("Sidekick", "USIDEKICK", "T123"), profile.identity)
        assertEquals(listOf("USIDEKICK", "USIDEKICK"), slack.requestedUsers)
        assertEquals(
            "USIDEKICK",
            assertIs<SlackBackedChatPlatformAdapter>(adapters.single()).botUsername,
        )
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableSidekick
private class SlackBootTestApplication {
    @Bean fun hostCoroutineScope(): CoroutineScope = CoroutineScope(SupervisorJob())

    @Bean
    fun slackActivityApi(): SlackActivityApi {
        val responses =
            ArrayDeque(
                listOf(
                    UsersInfoResponse().apply { error = "internal_error" },
                    UsersInfoResponse().apply {
                        isOk = true
                        user = User().apply { realName = "Sidekick" }
                    },
                )
            )
        return SlackActivityApi { 0 }.apply { userDetails = { responses.removeFirst() } }
    }

    @Bean
    @Primary
    fun testSlackConfig(slack: SlackActivityApi): AppConfig =
        AppConfig.builder()
            .slack(
                object : Slack() {
                    override fun methods(token: String) = slack.client
                }
            )
            .singleTeamBotToken("xoxb-test")
            .signingSecret("test")
            .build()
}

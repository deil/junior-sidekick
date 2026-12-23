package com.github.uncomplexco.sidekick.application.core

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProjectRegistrationTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `preparing paths for legacy conversation state does not register a project`() {
        val config = AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
        Files.createDirectories(config.stateDirectoryPath().resolve("slack/channels/C123"))
        val paths = virtualPathsFactory(config, ChatPlatform.SLACK)

        val workspace = paths.forConversation(ConversationId("C123", "thread"))

        assertTrue(Files.isDirectory(workspace.projectRoot))
        assertNull(sqliteProjectsRepository(config).findByUid("C123"))
    }
}

package com.github.uncomplexco.sidekick.application.core

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ProjectClassificationTest {
    @TempDir lateinit var directory: Path

    private fun config() =
        AgentConfig(
            "Sidekick",
            directory.resolve("state").toString(),
            directory.resolve("workspace").toString(),
        )

    @ParameterizedTest(name = "new channel {0} of kind {2} is registered as {3}")
    @CsvSource(
        "C123, PUBLIC, CHANNEL, PUBLIC, false",
        "C123, PRIVATE, CHANNEL, PRIVATE, true",
        "D123, DIRECT_MESSAGE, DM, DM, false",
        "G123, DIRECT_MESSAGE, GROUP_DM, DM, true",
    )
    fun `discovery persists channel metadata with a project ID`(
        channelId: String,
        visibility: ChannelVisibility,
        kind: ChannelKind,
        type: ProjectType,
        isShared: Boolean,
    ) = runBlocking {
        val config = config()
        val projects = Projects(sqliteProjectsRepository(config), ChatPlatform.SLACK)
        val chat =
            StubChatAdapter(
                channels =
                    mapOf(
                        channelId to
                            ChatChannelDetails(visibility, kind, isShared, "THOME", "platform")
                    )
            )

        val project = assertNotNull(projects.findOrDiscover(channelId, chat))

        assertNotNull(project.id)
        assertNotNull(project.channelDetailsUpdatedAt)
        assertEquals(project.createdAt, project.channelDetailsUpdatedAt)
        assertEquals(type, project.type)
        assertEquals(kind, project.channelKind)
        assertEquals(isShared, project.isShared)
        assertEquals("THOME", project.chatWorkspaceId)
        assertEquals("platform", project.name)
        assertEquals(ChatPlatform.SLACK, project.adapter)
        assertEquals(channelId, project.uid)
        assertEquals(channelId, project.externalRefId)
        assertEquals(listOf(channelId), chat.requestedProjects)
        val reloaded = sqliteProjectsRepository(config)
        assertEquals(project, reloaded.findByUid(channelId))
        assertEquals(listOf(project), reloaded.findByName(ChatPlatform.SLACK, "THOME", "platform"))
    }

    @Test
    fun `details without visibility do not register a project`() = runBlocking {
        val config = config()
        val projects = Projects(sqliteProjectsRepository(config), ChatPlatform.SLACK)
        val chat =
            StubChatAdapter(channels = mapOf("C123" to ChatChannelDetails(null, name = "platform")))

        val project = projects.findOrDiscover("C123", chat)

        assertNull(project)
        assertEquals(listOf("C123"), chat.requestedProjects)
        assertNull(sqliteProjectsRepository(config).findByUid("C123"))
    }
}

package com.github.uncomplexco.sidekick.application.tools

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.serialization.JSONObject
import ai.koog.serialization.JSONPrimitive
import ai.koog.serialization.kotlinx.KotlinxSerializer
import com.github.uncomplexco.sidekick.application.agent.tools.ToolAccess
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.application.chat.SlackUserInfoResponse
import com.github.uncomplexco.sidekick.application.chat.SlackUserProfile
import com.github.uncomplexco.sidekick.application.chat.SubagentStatus
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.tools.discord.DiscordChannelHistoryResult
import com.github.uncomplexco.sidekick.application.tools.discord.DiscordThreadHistoryResult
import com.github.uncomplexco.sidekick.application.tools.mcp.McpServerConfig
import com.github.uncomplexco.sidekick.application.tools.mcp.McpToolsConfig
import com.github.uncomplexco.sidekick.application.tools.slack.SlackUserSearchMatch
import com.github.uncomplexco.sidekick.application.tools.slack.SlackUserSearchResult
import com.github.uncomplexco.sidekick.application.tools.subagents.TaskTool
import com.github.uncomplexco.sidekick.application.tools.todos.TodoTool
import com.github.uncomplexco.sidekick.testing.CatalogChat
import com.github.uncomplexco.sidekick.testing.CatalogDiscordChat
import com.github.uncomplexco.sidekick.testing.CatalogMcpRegistry
import com.github.uncomplexco.sidekick.testing.CatalogMcpServer
import com.github.uncomplexco.sidekick.testing.CatalogOutput
import com.github.uncomplexco.sidekick.testing.CatalogSlackApi
import com.github.uncomplexco.sidekick.testing.CatalogSlackChat
import com.github.uncomplexco.sidekick.testing.ContextProbeTool
import com.github.uncomplexco.sidekick.testing.SubagentProgressChat
import com.github.uncomplexco.sidekick.testing.ToolCatalogFixture
import com.github.uncomplexco.sidekick.tools.SidekickToolContext
import com.github.uncomplexco.sidekick.tools.SidekickToolProvider
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir

class DefaultToolCatalogFactoryTest {
    @TempDir lateinit var root: Path

    @Test
    fun `Slack user ID search calls the active chat lookup and maps its profile`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val user =
            SlackUserProfile(
                id = "U123",
                username = "ada",
                displayName = "Ada L.",
                normalizedDisplayName = "Ada",
                realName = "Ada L",
                profileRealName = "Ada King",
                normalizedRealName = "Ada Lovelace",
                email = "ada@example.com",
                isBot = true,
            )
        val slack = CatalogSlackApi(mapOf("U123" to SlackUserInfoResponse(user)))
        val context = fixture.execution(chat = CatalogSlackChat(slack))
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val registry = catalog.bindOrchestrator(context)
        @Suppress("UNCHECKED_CAST")
        val tool =
            registry.getTool("slackUserSearch")
                as Tool<ToolFromCallable.Args, SlackUserSearchResult>
        val args =
            tool.decodeArgs(
                JSONObject(mapOf("userId" to JSONPrimitive(" U123 "))),
                KotlinxSerializer(),
            )

        val result = tool.execute(args)

        assertEquals(
            SlackUserSearchResult(
                ok = true,
                users =
                    listOf(
                        SlackUserSearchMatch(
                            "U123",
                            "ada",
                            "Ada",
                            "Ada Lovelace",
                            "ada@example.com",
                            true,
                        )
                    ),
            ),
            result,
        )
        assertEquals(listOf("U123"), slack.requestedUserIds)
    }

    @Test
    fun `delegates get development tools and communication reads without requester-facing tools`() =
        runBlocking {
            val fixture = ToolCatalogFixture(root)
            val context = fixture.execution()
            val catalog = fixture.catalogs.create(context.turn.conversation, null)

            val shared =
                setOf(
                    "Read",
                    "Todo",
                    "Task",
                    "Glob",
                    "Grep",
                    "bash",
                    "git__clone",
                    "git__push",
                    "git__pull",
                    "webFetch",
                    "activateSkill",
                    "currentDateTime",
                    "timestampToIsoUtc",
                    "slackThreadRead",
                    "slackChannelRead",
                    "slackChannelsList",
                    "slackUserSearch",
                    "slackFileRead",
                )
            val orchestrator =
                setOf(
                    "reloadSkills",
                    "attachFile",
                    "slackCanvasCreate",
                    "slackReactionAdd",
                    "enableTokenmaxxin",
                    "automations__create",
                    "automations__list",
                    "automations__update",
                    "automations__delete",
                )

            val sidekick = catalog.bindOrchestrator(context).names()
            val delegate = catalog.bindDelegate(context).names()

            assertTrue(delegate.containsAll(shared), "Missing shared tools: ${shared - delegate}")
            assertTrue(
                sidekick.containsAll(delegate + orchestrator),
                "Missing Sidekick tools: ${orchestrator - sidekick}",
            )
            assertTrue((delegate intersect orchestrator).isEmpty())
        }

    @Test
    fun `orchestrator Task publishes subagent progress through the explicit turn`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val chat = SubagentProgressChat()
        val explicit = SubagentProgressChat()
        val execution = fixture.execution(chat = chat)
        val context = execution.copy(output = execution.output.copy(lifecycle = explicit.recorder))
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val task = catalog.bindOrchestrator(context).getTool<TaskTool>()

        val result = task.execute(TaskTool.Args("Find owners", "Inspect the repo"))

        assertEquals("Task completed", result.output)
        assertEquals(
            listOf(SubagentStatus.ACTIVE, SubagentStatus.COMPLETED),
            explicit.recorder.events.map { it.status },
        )
        assertTrue(chat.recorder.events.isEmpty())
    }

    @Test
    fun `delegate Task reports activity through the explicit turn without publishing a row`() =
        runBlocking {
            val fixture = ToolCatalogFixture(root)
            val chat = SubagentProgressChat()
            val explicit = SubagentProgressChat()
            val execution = fixture.execution(chat = chat)
            val context =
                execution.copy(output = execution.output.copy(lifecycle = explicit.recorder))
            val catalog = fixture.catalogs.create(context.turn.conversation, null)
            val parent = catalog.bindOrchestrator(context).getTool<TaskTool>()
            parent.execute(TaskTool.Args("Inspect repository", "Inspect the project"))
            val task = fixture.runner.registries.single().getTool<TaskTool>()
            explicit.recorder.events.clear()
            explicit.recorder.progress.clear()

            val result = task.execute(TaskTool.Args("Find owners", "Inspect the repo"))

            assertEquals("Task completed", result.output)
            assertEquals(listOf("general task - Find owners", null), explicit.recorder.progress)
            assertTrue(explicit.recorder.events.isEmpty())
            assertTrue(chat.recorder.progress.isEmpty())
            assertTrue(chat.recorder.events.isEmpty())
        }

    @Test
    fun `headless Task does not publish a subagent row`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val chat = SubagentProgressChat()
        val context = fixture.execution(chat = chat, headless = true)
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val task = catalog.bindOrchestrator(context).getTool<TaskTool>()

        val result = task.execute(TaskTool.Args("Find owners", "Inspect the repo"))

        assertEquals("Task completed", result.output)
        assertTrue(chat.recorder.events.isEmpty())
    }

    @Test
    fun `orchestrator Todo publishes the supplied list through the explicit turn`() = runBlocking {
        // Arrange
        val fixture = ToolCatalogFixture(root)
        val chat = CatalogChat()
        val explicit = CatalogOutput()
        val context = fixture.execution(chat = chat)
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val registry =
            catalog.bindOrchestrator(
                context.copy(output = context.output.copy(lifecycle = explicit))
            )
        val todo = registry.getTool<TodoTool>()
        val todos =
            listOf(TodoTool.Item("Fix bug", TodoTool.Status.COMPLETED, TodoTool.Priority.HIGH))

        // Act
        val result = todo.execute(TodoTool.Args("Fix the bug", todos))

        // Assert
        assertEquals(todos, result)
        assertTrue(chat.output.statusMessages.isEmpty())
        assertEquals("todos", explicit.statusMessages.single().first)
        assertTrue(
            explicit.statusMessages
                .single()
                .second
                .startsWith("Fix the bug\n\n✓ Fix bug\n\n_todos as of ")
        )
    }

    @Test
    fun `delegate Todo returns success without publishing a message`() = runBlocking {
        // Arrange
        val fixture = ToolCatalogFixture(root)
        val chat = CatalogChat()
        val context = fixture.execution(chat = chat)
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val registry = catalog.bindDelegate(context)
        val todo = registry.getTool<TodoTool>()
        val todos =
            listOf(TodoTool.Item("Fix bug", TodoTool.Status.COMPLETED, TodoTool.Priority.HIGH))

        // Act
        val result = todo.execute(TodoTool.Args("Fix the bug", todos))

        // Assert
        assertEquals(todos, result)
        assertTrue(chat.output.statusMessages.isEmpty())
        assertTrue(chat.output.progress.isEmpty())
    }

    @TestFactory
    fun `headless Todo stays private on each chat platform`() =
        listOf("Slack" to CatalogSlackChat(), "Discord" to CatalogDiscordChat()).map { (name, chat)
            ->
            dynamicTest("$name headless Todo returns updates without publishing or refreshing") {
                runBlocking {
                    // Arrange
                    val fixture = ToolCatalogFixture(root)
                    val context = fixture.execution(chat = chat, headless = true)
                    val catalog = fixture.catalogs.create(context.turn.conversation, null)
                    val todo = catalog.bindOrchestrator(context).getTool<TodoTool>()
                    todo.execute(
                        TodoTool.Args(
                            "Run report",
                            listOf(
                                TodoTool.Item(
                                    "Collect data",
                                    TodoTool.Status.IN_PROGRESS,
                                    TodoTool.Priority.HIGH,
                                )
                            ),
                        )
                    )
                    val completed =
                        listOf(
                            TodoTool.Item(
                                "Collect data",
                                TodoTool.Status.COMPLETED,
                                TodoTool.Priority.HIGH,
                            )
                        )

                    // Act
                    val result = todo.execute(TodoTool.Args("Run report", completed))

                    // Assert
                    assertEquals(completed, result)
                    assertTrue(chat.output.statusMessages.isEmpty())
                    assertTrue(chat.output.statusRefreshes.isEmpty())
                    assertTrue(chat.output.progress.isEmpty())
                }
            }
        }

    @Test
    fun `orchestrator omits tools for disabled integrations`() = runBlocking {
        val fixture = ToolCatalogFixture(root, bashEnabled = false)
        val context = fixture.execution(chat = CatalogChat())
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val names = catalog.bindOrchestrator(context).names()

        assertFalse("bash" in names)
        assertFalse(names.any { it.startsWith("slack") || it.startsWith("discord") })
        assertFalse("attachFile" in names)
        assertFalse(names.any { it.startsWith("automations__") })
    }

    @Test
    fun `delegate omits tools for disabled integrations`() = runBlocking {
        val fixture = ToolCatalogFixture(root, bashEnabled = false)
        val context = fixture.execution(chat = CatalogChat())
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val names = catalog.bindDelegate(context).names()

        assertFalse("bash" in names)
        assertFalse(names.any { it.startsWith("slack") || it.startsWith("discord") })
        assertFalse("attachFile" in names)
        assertFalse(names.any { it.startsWith("automations__") })
    }

    @Test
    fun `Discord orchestrator gets Discord history without Slack tools`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val context = fixture.execution(chat = CatalogDiscordChat())
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val names = catalog.bindOrchestrator(context).names()

        assertContains(names, "discordChannelHistory")
        assertContains(names, "discordThreadHistory")
        assertFalse(names.any { it.startsWith("slack") })
    }

    @Test
    fun `Discord delegate gets Discord history without Slack tools`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val context = fixture.execution(chat = CatalogDiscordChat())
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val names = catalog.bindDelegate(context).names()

        assertContains(names, "discordChannelHistory")
        assertContains(names, "discordThreadHistory")
        assertFalse(names.any { it.startsWith("slack") })
    }

    @Test
    fun `a non-chat turn does not bind Discord history without a chat source`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val execution =
            fixture.execution(chat = CatalogDiscordChat(), headless = true, chatSource = null)
        val catalog = fixture.catalogs.create(execution.turn.conversation, null)

        val tools = catalog.bindOrchestrator(execution).names()

        assertFalse(tools.any { it.startsWith("discord") })
    }

    @Test
    fun `Discord channel history uses the turn channel when the session channel differs`() =
        runBlocking {
            val fixture = ToolCatalogFixture(root)
            val context =
                fixture.execution(
                    chat = CatalogDiscordChat(),
                    conversationId = ConversationId("999", "200"),
                    chatChannelId = "100",
                )
            val catalog = fixture.catalogs.create(context.turn.conversation, null)
            val registry = catalog.bindOrchestrator(context)
            @Suppress("UNCHECKED_CAST")
            val tool =
                registry.getTool("discordChannelHistory")
                    as Tool<ToolFromCallable.Args, DiscordChannelHistoryResult>
            val args = tool.decodeArgs(JSONObject(emptyMap()), KotlinxSerializer())

            val result = tool.execute(args)

            assertEquals("100", result.channelId)
            assertEquals("History", result.messages.single().text)
        }

    @Test
    fun `delegated Discord thread history retains the turn channel as its scope`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val context =
            fixture.execution(
                chat = CatalogDiscordChat(),
                conversationId = ConversationId("999", "200"),
                chatChannelId = "100",
            )
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val parent = catalog.bindOrchestrator(context).getTool<TaskTool>()
        parent.execute(TaskTool.Args("Inspect thread", "Read thread 300"))
        @Suppress("UNCHECKED_CAST")
        val tool =
            fixture.runner.registries.single().getTool("discordThreadHistory")
                as Tool<ToolFromCallable.Args, DiscordThreadHistoryResult>
        val args =
            tool.decodeArgs(
                JSONObject(mapOf("thread_id" to JSONPrimitive("300"))),
                KotlinxSerializer(),
            )

        val result = tool.execute(args)

        assertEquals("100", result.channelId)
        assertEquals("300", result.threadId)
        assertEquals("History", result.messages.single().text)
    }

    @Test
    fun `orchestrator-only extensions bind only for the orchestrator`() = runBlocking {
        var publicationBindings = 0
        val provider = SidekickToolProvider {
            listOf(
                ToolRegistration<SidekickToolContext>(
                    "extension-publish",
                    ToolAccess.ORCHESTRATOR_ONLY,
                ) {
                    publicationBindings++
                    listOf(ContextProbeTool("extensionPublish", "published"))
                }
            )
        }
        val fixture = ToolCatalogFixture(root, providers = listOf(provider))
        val context = fixture.execution()
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val delegate = catalog.bindDelegate(context).names()
        val orchestrator = catalog.bindOrchestrator(context).names()

        assertFalse("extensionPublish" in delegate)
        assertContains(orchestrator, "extensionPublish")
        assertEquals(1, publicationBindings)
    }

    @Test
    fun `shared extension tools resolve paths in each delegate workspace`() = runBlocking {
        val provider = SidekickToolProvider {
            listOf(
                ToolRegistration<SidekickToolContext>("extension-read", ToolAccess.SHARED) {
                    listOf(
                        ContextProbeTool(
                            "extensionRead",
                            it.resolvePath("/work/output.txt").toString(),
                        )
                    )
                }
            )
        }
        val fixture = ToolCatalogFixture(root, providers = listOf(provider))
        val first = fixture.execution("first")
        val second = fixture.execution("second")
        val catalog = fixture.catalogs.create(first.turn.conversation, null)

        val firstTools = catalog.bindDelegate(first)
        val secondTools = catalog.bindDelegate(second)
        val firstOutput = firstTools.getTool<ContextProbeTool>().execute(JSONObject(emptyMap()))
        val secondOutput = secondTools.getTool<ContextProbeTool>().execute(JSONObject(emptyMap()))
        val firstRead = firstTools.getTool("Read")
        val secondRead = secondTools.getTool("Read")

        assertEquals(root.resolve("first/work/output.txt").toString(), firstOutput)
        assertEquals(root.resolve("second/work/output.txt").toString(), secondOutput)
        assertNotSame(firstRead, secondRead)
    }

    @Test
    fun `delegates get shared MCP tools and omit orchestrator-only MCP tools`() = runBlocking {
        val source =
            CatalogMcpServer(
                listOf(
                    ToolRegistration("mcp-read", ToolAccess.SHARED) {
                        listOf(ContextProbeTool("mcpRead", "read"))
                    },
                    ToolRegistration("mcp-message", ToolAccess.ORCHESTRATOR_ONLY) {
                        listOf(ContextProbeTool("mcpMessage", "sent"))
                    },
                )
            )
        val mcp = CatalogMcpRegistry { listOf(source) }
        val fixture = ToolCatalogFixture(root, mcpServersRegistry = mcp)
        val context = fixture.execution()
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        val delegate = catalog.bindDelegate(context).names()
        val orchestrator = catalog.bindOrchestrator(context).names()

        assertContains(delegate, "mcpRead")
        assertFalse("mcpMessage" in delegate)
        assertContains(orchestrator, "mcpMessage")
    }

    @Test
    fun `shared MCP tools bind fresh wrappers to each delegate work root`() = runBlocking {
        val source =
            CatalogMcpServer(
                listOf(
                    ToolRegistration("mcp-read", ToolAccess.SHARED) { path ->
                        listOf(ContextProbeTool("mcpRead", path.toString()))
                    }
                )
            )
        val mcp = CatalogMcpRegistry { listOf(source) }
        val fixture = ToolCatalogFixture(root, mcpServersRegistry = mcp)
        val first = fixture.execution("first")
        val second = fixture.execution("second")
        val catalog = fixture.catalogs.create(first.turn.conversation, null)

        val firstRead = catalog.bindDelegate(first).getTool<ContextProbeTool>()
        val secondRead = catalog.bindDelegate(second).getTool<ContextProbeTool>()
        val firstOutput = firstRead.execute(JSONObject(emptyMap()))
        val secondOutput = secondRead.execute(JSONObject(emptyMap()))

        assertNotSame(firstRead, secondRead)
        assertEquals(root.resolve("first/work").toString(), firstOutput)
        assertEquals(root.resolve("second/work").toString(), secondOutput)
    }

    @Test
    fun `catalogs for the same conversation and requester close independently`() = runBlocking {
        val firstServer = mcpServer(id = "grafana", toolName = "mcpFirst")
        val secondServer = mcpServer(id = "grafana", toolName = "mcpSecond")
        val servers = ArrayDeque(listOf(firstServer, secondServer))
        val mcp = CatalogMcpRegistry { listOf(servers.removeFirst()) }
        val fixture = ToolCatalogFixture(root, mcpServersRegistry = mcp)
        val context = fixture.execution()
        val conversation = context.turn.conversation
        val requester = MessageAuthor("ada", null)
        val first = fixture.catalogs.create(conversation, requester)
        val second = fixture.catalogs.create(conversation, requester)
        val firstTools = first.bindOrchestrator(context).names()

        first.close()
        val secondTools = second.bindOrchestrator(context).names()

        assertEquals(setOf("mcpFirst"), firstTools.filter { it.startsWith("mcp") }.toSet())
        assertEquals(setOf("mcpSecond"), secondTools.filter { it.startsWith("mcp") }.toSet())
        assertEquals(1, firstServer.closeCount)
        assertEquals(0, secondServer.closeCount)
    }

    @Test
    fun `closing a catalog closes each connection it owns once`() = runBlocking {
        val grafana = mcpServer(id = "grafana", toolName = "mcpListDatasources")
        val linear = mcpServer(id = "linear", toolName = "mcpListIssues")
        val mcp = CatalogMcpRegistry { listOf(grafana, linear) }
        val fixture = ToolCatalogFixture(root, mcpServersRegistry = mcp)
        val context = fixture.execution()
        val catalog = fixture.catalogs.create(context.turn.conversation, null)

        catalog.close()

        assertEquals(1, grafana.closeCount)
        assertEquals(1, linear.closeCount)
    }

    @Test
    fun `MCP tools default to orchestrator-only access`() {
        val server = McpServerConfig()

        val access = server.accessFor("build")

        assertEquals(ToolAccess.ORCHESTRATOR_ONLY, access)
    }

    @Test
    fun `MCP tools inherit a shared server default without a tool override`() {
        val server =
            McpServerConfig(
                defaultToolAccess = ToolAccess.SHARED,
                toolAccess = mapOf("sendMessage" to ToolAccess.ORCHESTRATOR_ONLY),
            )

        val access = server.accessFor("build")

        assertEquals(ToolAccess.SHARED, access)
    }

    @Test
    fun `MCP message override takes precedence over a shared server default`() {
        val server =
            McpServerConfig(
                defaultToolAccess = ToolAccess.SHARED,
                toolAccess = mapOf("sendMessage" to ToolAccess.ORCHESTRATOR_ONLY),
            )

        val access = server.accessFor("sendMessage")

        assertEquals(ToolAccess.ORCHESTRATOR_ONLY, access)
    }

    @Test
    fun `MCP history override takes precedence over an orchestrator-only server default`() {
        val server =
            McpServerConfig(
                defaultToolAccess = ToolAccess.ORCHESTRATOR_ONLY,
                toolAccess = mapOf("readHistory" to ToolAccess.SHARED),
            )

        val access = server.accessFor("readHistory")

        assertEquals(ToolAccess.SHARED, access)
    }

    @Test
    fun `interactive MCP authentication is orchestrator-only while status is shared`() =
        runBlocking {
            val mcp = McpToolsConfig().apply { servers = listOf(McpServerConfig(id = "test")) }
            val fixture = ToolCatalogFixture(root, mcp = mcp)
            val context = fixture.execution()
            val catalog = fixture.catalogs.create(context.turn.conversation, null)

            val orchestrator = catalog.bindOrchestrator(context).names()
            val delegate = catalog.bindDelegate(context).names()

            assertEquals(
                setOf("get_mcp_status_test"),
                orchestrator.filter { it.startsWith("get_mcp_status_") }.toSet(),
            )
            assertContains(orchestrator, "connect_mcp_test")
            assertEquals(
                setOf("get_mcp_status_test"),
                delegate.filter { it.startsWith("get_mcp_status_") }.toSet(),
            )
            assertFalse("connect_mcp_test" in delegate)
        }

    @Test
    fun `Task binds a fresh delegate execution for each launch`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val parent = fixture.execution()
        val catalog = fixture.catalogs.create(parent.turn.conversation, null)
        val registry = catalog.bindOrchestrator(parent)
        val task = registry.getTool<TaskTool>()
        val parentRead = registry.getTool("Read")

        val first = task.execute(TaskTool.Args("Inspect repository", "Inspect the project"))
        val second = task.execute(TaskTool.Args("Inspect again", "Inspect again"))
        val runIds = fixture.runner.runIds
        val registries = fixture.runner.registries
        val firstRead = registries.first().getTool("Read")
        val secondRead = registries.last().getTool("Read")

        assertEquals("Task completed", first.output)
        assertEquals("Task completed", second.output)
        assertEquals(2, runIds.size)
        assertNotEquals(runIds.first().runId, runIds.last().runId)
        assertEquals(parent.turn.conversation.conversationId, runIds.first().conversationId)
        assertNotSame(parentRead, firstRead)
        assertNotSame(firstRead, secondRead)
    }

    @Test
    fun `Task starts a delegate with fixed shared access`() = runBlocking {
        val fixture = ToolCatalogFixture(root)
        val parent = fixture.execution()
        val catalog = fixture.catalogs.create(parent.turn.conversation, null)
        val orchestrator = catalog.bindOrchestrator(parent)
        val orchestratorNames = orchestrator.names()
        val task = orchestrator.getTool<TaskTool>()

        val result = task.execute(TaskTool.Args("Inspect repository", "Inspect the project"))
        val delegate = fixture.runner.registries.single().names()

        assertEquals("Task completed", result.output)
        assertContains(delegate, "bash")
        assertContains(delegate, "Todo")
        assertContains(delegate, "Task")
        assertContains(orchestratorNames, "attachFile")
        assertFalse("attachFile" in delegate)
    }

    @Test
    fun `subagents can delegate but their children cannot delegate further`() = runBlocking {
        // Arrange
        val fixture = ToolCatalogFixture(root)
        val parent = fixture.execution()
        val catalog = fixture.catalogs.create(parent.turn.conversation, null)
        val task = catalog.bindOrchestrator(parent).getTool<TaskTool>()
        task.execute(TaskTool.Args("Inspect repository", "Inspect the project"))
        val childTools = fixture.runner.registries.single()
        val childTask = childTools.getTool<TaskTool>()
        val childRead = childTools.getTool("Read")

        // Act
        val result = childTask.execute(TaskTool.Args("Check tests", "Inspect the tests"))
        val records = fixture.taskPersistence.committedTasks().map { it.first }
        val grandchildTools = fixture.runner.registries.last()
        val grandchildRead = grandchildTools.getTool("Read")
        val grandchildNames = grandchildTools.names()

        // Assert
        assertEquals("Task completed", result.output)
        assertEquals(fixture.runner.runIds.map { it.runId }, records.map { it.uid })
        assertEquals(listOf(null, null), records.map { it.parentSessionId })
        assertEquals(2, fixture.runner.runIds.size)
        assertFalse("Task" in grandchildNames)
        assertContains(grandchildNames, "Read")
        assertContains(grandchildNames, "bash")
        assertFalse("attachFile" in grandchildNames)
        assertNotSame(childRead, grandchildRead)
    }

    @Test
    fun `nested Tasks borrow the same open MCP connection with fresh tools`() = runBlocking {
        val server =
            CatalogMcpServer(
                listOf(
                    ToolRegistration("mcp-read", ToolAccess.SHARED) { path ->
                        listOf(ContextProbeTool("mcpRead", path.toString()))
                    }
                )
            )
        val mcp = CatalogMcpRegistry { listOf(server) }
        val fixture = ToolCatalogFixture(root, mcpServersRegistry = mcp)
        val parent = fixture.execution()
        val conversation = parent.turn.conversation
        val catalog = fixture.catalogs.create(conversation, MessageAuthor("ada", null))
        val parentTools = catalog.bindOrchestrator(parent)
        val task = parentTools.getTool<TaskTool>()
        val parentRead = parentTools.getTool<ContextProbeTool>()
        val first = task.execute(TaskTool.Args("Inspect repository", "Inspect the project"))
        val childTools = fixture.runner.registries.single()
        val childTask = childTools.getTool<TaskTool>()
        val childRead = childTools.getTool<ContextProbeTool>()

        val result = childTask.execute(TaskTool.Args("Check tests", "Inspect the tests"))
        val grandchildRead = fixture.runner.registries.last().getTool<ContextProbeTool>()
        val workRoot = grandchildRead.execute(JSONObject(emptyMap()))

        assertEquals("Task completed", first.output)
        assertEquals("Task completed", result.output)
        assertEquals(
            listOf(
                CatalogMcpRegistry.Discovery(
                    conversation.conversationId,
                    "ada",
                    conversation.virtualPaths.workRoot,
                )
            ),
            mcp.discoveries,
        )
        assertNotSame(parentRead, childRead)
        assertNotSame(parentRead, grandchildRead)
        assertNotSame(childRead, grandchildRead)
        assertEquals(root.resolve("parent/work").toString(), workRoot)
        assertEquals(0, server.closeCount)
    }

    private fun mcpServer(id: String, toolName: String) =
        CatalogMcpServer(
            listOf(
                ToolRegistration(toolName, ToolAccess.SHARED) {
                    listOf(ContextProbeTool(toolName, id))
                }
            ),
            id = id,
        )

    private fun ToolRegistry.names(): Set<String> = tools.map { it.name }.toSet()
}

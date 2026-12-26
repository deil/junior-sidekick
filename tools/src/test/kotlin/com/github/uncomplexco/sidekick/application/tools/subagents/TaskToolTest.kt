package com.github.uncomplexco.sidekick.application.tools.subagents

import ai.koog.agents.core.tools.ToolException
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.serialization.kotlinx.KotlinxSerializer
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.koog.QueuedPromptExecutor
import com.github.uncomplexco.sidekick.application.agent.openRouterExecutor
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPaths
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.SubagentStatus
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.conversation.AiModelProfile
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.Task
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.ConversationHistory
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.testing.CancellingSubagentRunner
import com.github.uncomplexco.sidekick.testing.FailingSubagentRunner
import com.github.uncomplexco.sidekick.testing.RecordingSubagentRunner
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.SubagentProgressRecorder
import com.github.uncomplexco.sidekick.testing.SubagentSessionProbe
import com.github.uncomplexco.sidekick.testing.TaskPersistenceFixture
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mockStatic

class TaskToolTest {
    @TempDir lateinit var tempDir: Path
    private val persistence by lazy { TaskPersistenceFixture(tempDir) }
    private val availableSubagents =
        listOf(Subagent("general", "General-purpose subagent", "Prompt"))

    @Test
    fun `persisted session uid matches the active Koog runtime session key`() = runBlocking {
        val config =
            KoogConfig(
                "unused",
                "Test",
                "",
                "test",
                "test",
                "low",
                "test",
                "test",
                "medium",
                "test",
                "test",
                "high",
                "image",
                10,
            )
        val runner =
            KoogSubagentRunner(config, { SubagentCatalog(availableSubagents) }, StubSkillsCatalog())
        var runtimeSessionId: String? = null
        lateinit var committedDuringRun: Pair<Task, Session>
        val probe = SubagentSessionProbe { sessionId ->
            runtimeSessionId = sessionId
            committedDuringRun = persistence.committedTasks().single()
        }
        val task = tool(runner, bindTools = { ToolRegistry { tool(probe) } })
        val executor =
            QueuedPromptExecutor(
                Message.Assistant(
                    parts = listOf(MessagePart.Tool.Call("call-1", probe.name, "{}")),
                    metaInfo = ResponseMetaInfo.Empty,
                ),
                Message.Assistant("Done", ResponseMetaInfo.Empty),
            )

        val result =
            mockStatic(
                    Class.forName("com.github.uncomplexco.sidekick.application.agent.OpenRouterKt")
                )
                .use { model ->
                    model
                        .`when`<PromptExecutor> { config.openRouterExecutor() }
                        .thenReturn(executor)
                    task.execute(TaskTool.Args("Inspect the repo", "Check the current session"))
                }

        val (record, session) = committedDuringRun
        assertEquals(TaskTool.Result(record.uid, "Done"), result)
        assertEquals(session.uid, runtimeSessionId)
        assertNotEquals(record.uid, session.uid)
        assertEquals(listOf(committedDuringRun), persistence.committedTasks())
    }

    @Test
    fun `task is active while the subagent runs and completed when it returns`() = runBlocking {
        val output = SubagentProgressRecorder()
        var statusDuringRun: SubagentStatus? = null
        val runner =
            RecordingSubagentRunner(
                "done",
                onRun = {
                    statusDuringRun = output.events.single().status
                },
            )
        val task = tool(runner, subagentOutput = output)

        val result = task.execute(TaskTool.Args("Find owners", "Inspect the repo"))

        assertEquals("done", result.output)
        assertEquals(SubagentStatus.ACTIVE, statusDuringRun)
        assertEquals(
            listOf(SubagentStatus.ACTIVE, SubagentStatus.COMPLETED),
            output.events.map { it.status },
        )
        assertEquals(
            listOf(runner.agentIds.single(), runner.agentIds.single()),
            output.events.map { it.id },
        )
        assertEquals(listOf("Find owners", "Find owners"), output.events.map { it.description })
        assertEquals(listOf("general", "general"), output.events.map { it.type })
    }

    @Test
    fun `failed subagent is reported as failed rather than completed`() {
        val output = SubagentProgressRecorder()
        val task = tool(FailingSubagentRunner(), subagentOutput = output)

        assertThrows<ToolException.ValidationFailure> {
            runBlocking { task.execute(TaskTool.Args("Find owners", "Inspect the repo")) }
        }

        assertEquals(
            listOf(SubagentStatus.ACTIVE, SubagentStatus.FAILED),
            output.events.map { it.status },
        )
        assertEquals(output.events.first().id, output.events.last().id)
    }

    @Test
    fun `cancelled subagent is reported as cancelled and cancellation propagates`() {
        val output = SubagentProgressRecorder()
        val cancellation = CancellationException("Cancelled")
        val task = tool(CancellingSubagentRunner(cancellation), subagentOutput = output)

        val thrown =
            assertThrows<CancellationException> {
                runBlocking { task.execute(TaskTool.Args("Find owners", "Inspect the repo")) }
            }

        assertSame(cancellation, thrown)
        assertEquals(
            listOf(SubagentStatus.ACTIVE, SubagentStatus.CANCELLED),
            output.events.map { it.status },
        )
    }

    @Test
    fun `invalid Task does not publish a subagent row`() {
        val output = SubagentProgressRecorder()
        val runner = RecordingSubagentRunner("done")
        val task = tool(runner, subagentOutput = output)

        assertThrows<ToolException.ValidationFailure> {
            runBlocking { task.execute(TaskTool.Args(" ", "Inspect the repo")) }
        }

        assertEquals(0, persistence.committedSessionCount())
        assertEquals(emptyList(), persistence.committedTasks())
        assertEquals(emptyList(), output.events)
        assertEquals(emptyList(), runner.prompts)
    }

    @Test
    fun `description lists available agent types`() {
        val tool = tool(RecordingSubagentRunner("ok"))

        assertContains(
            tool.descriptor.description,
            "Available agent types and the tools they have access to:",
        )
        assertContains(tool.descriptor.description, "  - general: General-purpose subagent")
    }

    @Test
    fun `runs subagent with prompt type and status`() {
        val runner = RecordingSubagentRunner("x".repeat(50_010))
        val chat = RecordingChatPlatform()
        val tool = tool(runner, chat)

        val result = runBlocking {
            tool.execute(TaskTool.Args(description = "Find owners", prompt = "Inspect the repo"))
        }

        assertEquals(listOf("Inspect the repo"), runner.prompts)
        assertEquals(listOf("general"), runner.subagentTypes)
        assertEquals("x".repeat(50_010), result.output)
        assertEquals(listOf("general task - Find owners", null), chat.continuedWith)
    }

    @Test
    fun `rejects invalid task arguments before updating status`() {
        val runner = RecordingSubagentRunner("ok")
        val chat = RecordingChatPlatform()
        val tool = tool(runner, chat)

        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args(" ", "Inspect", "general")) }
        }
        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args("x".repeat(81), "Inspect", "general")) }
        }
        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args("Find", " ", "general")) }
        }
        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args("Find", "x".repeat(10_001), "general")) }
        }
        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args("Find", "Inspect", " ")) }
        }
        assertThrows<ToolException.ValidationFailure> {
            runBlocking { tool.execute(TaskTool.Args("Find", "Inspect", "missing")) }
        }

        assertEquals(emptyList(), runner.prompts)
        assertEquals(emptyList(), chat.continuedWith)
    }

    @Test
    fun `converts runner failure to tool failure and restores thinking`() {
        val chat = RecordingChatPlatform()
        val tool = tool(FailingSubagentRunner(), chat)

        val error =
            assertThrows<ToolException.ValidationFailure> {
                runBlocking { tool.execute(TaskTool.Args("Find", "Inspect", "general")) }
            }

        val (record, _) = persistence.committedTasks().single()
        assertEquals(
            buildJsonObject {
                put("task_id", record.uid)
                put("error", "boom")
            },
            Json.parseToJsonElement(error.message),
        )
        assertEquals(listOf("general task - Find", null), chat.continuedWith)
    }

    @Test
    fun `task and session are committed before execution and the tool returns the stored uid`() =
        runBlocking {
            lateinit var committedDuringRun: List<Pair<Task, Session>>
            val runner =
                RecordingSubagentRunner("Done \"as requested\"") {
                    committedDuringRun = persistence.committedTasks()
                }
            val task = tool(runner)

            val result =
                task.execute(TaskTool.Args(" Find owners ", " Inspect the repo\n", " general "))
            val output = task.encodeResultToString(result, KotlinxSerializer())

            val (record, session) = committedDuringRun.single()
            assertEquals(listOf(record to session), persistence.committedTasks())
            assertEquals(1, persistence.committedSessionCount())
            assertEquals(runner.runIds.single().runId, record.uid)
            assertEquals("task-${UUID.fromString(record.uid.removePrefix("task-"))}", record.uid)
            assertEquals(
                buildJsonObject {
                    put("task_id", record.uid)
                    put("output", "Done \"as requested\"")
                },
                Json.parseToJsonElement(output),
            )
            assertEquals("Find owners", record.description)
            assertEquals("general", record.subagentType)
            assertEquals(" Inspect the repo\n", record.prompt)
            assertEquals(session.startedAt, record.startedAt)
            assertNull(record.parentSessionId)
            assertNull(session.projectId)
        }

    @Test
    fun `each task gets a fresh agent and run in the parent conversation`() = runBlocking {
        val runner = RecordingSubagentRunner("ok")
        val task = tool(runner)

        task.execute(TaskTool.Args("Find", "Inspect"))
        task.execute(TaskTool.Args("Find again", "Inspect again"))

        assertNotEquals(runner.agentIds[0], runner.agentIds[1])
        assertNotEquals(runner.runIds[0].runId, runner.runIds[1].runId)
        assertNotEquals(runner.agentIds[0], runner.runIds[0].runId)
        assertEquals(
            List(2) { ConversationId("C123", "1.23") },
            runner.runIds.map { it.conversationId },
        )
    }

    @Test
    fun `task run ID matches the context used to bind its tools`() = runBlocking {
        val runner = RecordingSubagentRunner("ok")
        val boundContexts = mutableListOf<TurnContext>()
        val task =
            tool(
                runner,
                bindTools = {
                    boundContexts += it
                    ToolRegistry.EMPTY
                },
            )

        task.execute(TaskTool.Args("Find", "Inspect"))

        assertEquals(boundContexts.single().turnId, runner.runIds.single().runId)
        assertSame(boundContexts.single().conversation.virtualPaths, runner.virtualPaths.single())
        assertSame(boundContexts.single().conversation, runner.conversations.single())
        assertNotEquals("turn-1", runner.runIds.single().runId)
    }

    @Test
    fun `completed task reports child usage to parent`() = runBlocking {
        val usage = AgentUsageStats(2, 100, 20)
        val reported = mutableListOf<AgentUsageStats>()
        val task = tool(RecordingSubagentRunner("ok", usage), onUsage = reported::add)

        val result = task.execute(TaskTool.Args("Find", "Inspect"))

        assertEquals("ok", result.output)
        assertEquals(listOf(usage), reported)
    }

    @Test
    fun `failed task reports partial usage before returning tool failure`() {
        val usage = AgentUsageStats(1, 30, 8)
        val reported = mutableListOf<AgentUsageStats>()
        val task = tool(FailingSubagentRunner(usage = usage), onUsage = reported::add)

        assertThrows<ToolException.ValidationFailure> {
            runBlocking { task.execute(TaskTool.Args("Find", "Inspect")) }
        }

        assertEquals(listOf(usage), reported)
    }

    @Test
    fun `cancellation propagates and restores thinking without reporting completion`() {
        val cancellation = CancellationException("Cancelled")
        val chat = RecordingChatPlatform()
        val reported = mutableListOf<AgentUsageStats>()
        val task = tool(CancellingSubagentRunner(cancellation), chat, reported::add)

        val error =
            assertThrows<CancellationException> {
                runBlocking { task.execute(TaskTool.Args("Find", "Inspect")) }
            }

        assertSame(cancellation, error)
        assertEquals(listOf("general task - Find", null), chat.continuedWith)
        assertEquals(emptyList(), reported)
    }

    private fun tool(
        runner: SubagentRunner,
        chat: RecordingChatPlatform = RecordingChatPlatform(),
        onUsage: (AgentUsageStats) -> Unit = {},
        bindTools: suspend (TurnContext) -> ToolRegistry = { ToolRegistry.EMPTY },
        subagentOutput: TurnLifecycle? = chat.outputChannel.lifecycle,
    ): TaskTool =
        TaskTool(
            runner = runner,
            taskRecorder = persistence.taskRecorder,
            ctx = turnContext(tempDir),
            activityReporter = chat.outputChannel.lifecycle,
            availableSubagents = availableSubagents,
            onSubagentCompleted = onUsage,
            bindTools = bindTools,
            subagentOutput = subagentOutput,
        )
}

private class RecordingChatPlatform : ChatPlatformAdapter {
    override val platform = ChatPlatform.SLACK
    override val botUsername = "USIDEKICK"
    val continuedWith = mutableListOf<String?>()
    private val output =
        object : TurnLifecycle, ResponseDelivery {
            override fun begin() = Unit

            override fun progress(text: String?) {
                continuedWith += text
            }

            override fun end() = Unit

            override suspend fun markProcessing(event: ChatMessageEvent) = Unit

            override suspend fun deliver(
                response: AgentResponse,
                metadata: ResponseMetadata,
            ): PublishedMessage = PublishedMessage("reply", 1)

            override suspend fun markCompleted(event: ChatMessageEvent) = Unit

            override suspend fun markFailed(event: ChatMessageEvent) = Unit
        }
    val outputChannel = OutputChannel(delivery = output, lifecycle = output, adapter = this)

    override fun openTurn(event: ChatMessageEvent): OutputChannel = outputChannel

    override fun openTurn(destination: ChatDestination): OutputChannel = outputChannel

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = files
}

private fun turnContext(tempDir: Path): TurnContext =
    TurnContext(
        conversation =
            ConversationContext(
                conversationId = ConversationId("C123", "1.23"),
                virtualPaths = VirtualPaths(tempDir, tempDir, tempDir, tempDir, tempDir),
                history = ConversationHistory(emptyList(), emptyList(), hasKoogMessages = false),
                mcpServers = emptyList(),
            ),
        turnId = "turn-1",
        lastMessageId = "message-1",
        sessionFiles = emptyList(),
        aiModelProfile = AiModelProfile.NORMAL,
    )

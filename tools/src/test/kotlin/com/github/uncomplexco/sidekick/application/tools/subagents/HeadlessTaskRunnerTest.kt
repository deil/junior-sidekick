package com.github.uncomplexco.sidekick.application.tools.subagents

import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.serialization.JSONObject
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.application.agent.AgentRunResult
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.koog.QueuedPromptExecutor
import com.github.uncomplexco.sidekick.application.agent.openRouterExecutor
import com.github.uncomplexco.sidekick.application.agent.tools.ToolAccess
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.CatalogMcpRegistry
import com.github.uncomplexco.sidekick.testing.CatalogMcpServer
import com.github.uncomplexco.sidekick.testing.CatalogSubagentRunner
import com.github.uncomplexco.sidekick.testing.ContextProbeTool
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.SubagentSessionProbe
import com.github.uncomplexco.sidekick.testing.ToolCatalogFixture
import com.github.uncomplexco.sidekick.tools.SidekickToolProvider
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mockStatic

class HeadlessTaskRunnerTest {
    @TempDir lateinit var directory: Path
    private val general = Subagent("general", "General", "Answer the question")

    @Test
    fun `accepted API run commits a session with the active Koog key and no root task`() =
        runBlocking {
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
            val subagents = SubagentCatalogProvider { SubagentCatalog(listOf(general)) }
            lateinit var runtimeSessionId: String
            val sessionReads = mutableListOf<Pair<Instant, List<Session>>>()
            val probe = SubagentSessionProbe { runtimeSessionId = it }
            val provider = SidekickToolProvider {
                listOf(ToolRegistration(probe.name, ToolAccess.SHARED) { listOf(probe) })
            }
            val fixture = ToolCatalogFixture(directory, providers = listOf(provider))
            val persistence = fixture.taskPersistence
            val executor =
                QueuedPromptExecutor(
                    Message.Assistant(
                        parts = listOf(MessagePart.Tool.Call("call-1", probe.name, "{}")),
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                    Message.Assistant("Done", ResponseMetaInfo.Empty),
                    beforeResponse = {
                        sessionReads += Instant.now() to persistence.committedSessions()
                    },
                )
            val runner = runner(fixture, KoogSubagentRunner(config, subagents, StubSkillsCatalog()))
            val submittedAt = Instant.now()

            val (runs, submission) =
                mockStatic(
                        Class.forName(
                            "com.github.uncomplexco.sidekick.application.agent.OpenRouterKt"
                        )
                    )
                    .use { model ->
                        model
                            .`when`<PromptExecutor> { config.openRouterExecutor() }
                            .thenReturn(executor)
                        coroutineScope {
                            val runs =
                                PublicTaskRuns(subagents, runner, SidekickCoroutineScope(this))
                            runs to runs.submit("ci", "general", "Find the answer")
                        }
                    }

            val id = assertIs<PublicTaskRuns.Submission.Accepted>(submission).id
            assertEquals(PublicTaskRuns.Status.Completed("Done"), runs.status("ci", id))
            val (observedAt, rows) = sessionReads.first()
            val committedDuringRun = rows.single()
            assertEquals("api-task-$id:api-task-$id-api-task-$id", runtimeSessionId)
            assertEquals(runtimeSessionId, committedDuringRun.uid)
            assertNull(committedDuringRun.projectId)
            assertTrue(committedDuringRun.startedAt in submittedAt..observedAt)
            assertEquals(listOf(committedDuringRun), persistence.committedSessions())
            assertEquals(0, persistence.committedTaskCount())
        }

    @Test
    fun `isolated run discovers MCP tools and keeps the connection open until completion`() =
        runBlocking {
            val runId = "api-task-mcp"
            val server = mcpServer()
            val mcp = CatalogMcpRegistry { listOf(server) }
            val fixture = ToolCatalogFixture(directory, mcpServersRegistry = mcp)
            lateinit var probeResult: String
            val closesDuringRun = mutableListOf<Int>()
            val subagents = CatalogSubagentRunner { registry ->
                val probe = registry.getTool("test__probe") as ContextProbeTool
                probeResult = probe.execute(JSONObject(emptyMap()))
                closesDuringRun += server.closeCount
            }
            val runner = runner(fixture, subagents)

            val result = runner.runIsolated(runId, general, "Find the answer")

            assertIs<AgentRunResult.Completed<String>>(result)
            val workRoot = directory.resolve("data/workspaces/tasks/$runId/work")
            assertEquals(
                listOf(CatalogMcpRegistry.Discovery(ConversationId(runId, runId), null, workRoot)),
                mcp.discoveries,
            )
            assertEquals("Connected", probeResult)
            assertEquals(listOf(0), closesDuringRun)
            assertEquals(1, server.closeCount)
        }

    @Test
    fun `isolated run closes its MCP connection and propagates a thrown failure`() = runBlocking {
        val server = mcpServer()
        val mcp = CatalogMcpRegistry { listOf(server) }
        val fixture = ToolCatalogFixture(directory, mcpServersRegistry = mcp)
        val failure = IllegalStateException("Subagent failed")
        val runner = runner(fixture, CatalogSubagentRunner { throw failure })

        val result = runCatching {
            runner.runIsolated("api-task-failed", general, "Find the answer")
        }

        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, server.closeCount)
    }

    @Test
    fun `cancelling an isolated run lets its suspending MCP close complete`() = runBlocking {
        val server = mcpServer { yield() }
        val mcp = CatalogMcpRegistry { listOf(server) }
        val fixture = ToolCatalogFixture(directory, mcpServersRegistry = mcp)
        val started = CompletableDeferred<Unit>()
        val subagents = CatalogSubagentRunner {
            started.complete(Unit)
            awaitCancellation()
        }
        val runner = runner(fixture, subagents)

        val run = async { runner.runIsolated("api-task-cancelled", general, "Find the answer") }
        withTimeout(10.seconds) { started.await() }
        run.cancel()
        val result = runCatching { run.await() }

        assertIs<CancellationException>(result.exceptionOrNull())
        assertEquals(1, server.closeCount)
    }

    @Test
    fun `headless run seeds its workspace from the configured templates`() = runBlocking {
        val fixture = ToolCatalogFixture(directory)
        val templates = fixture.config.workspaceLayout().templatesDirectoryPath()
        val workTemplate = Files.createDirectory(templates.resolve("work"))
        val projectTemplate = Files.createDirectory(templates.resolve("project"))
        Files.writeString(workTemplate.resolve("starter.txt"), "Work starter")
        Files.writeString(projectTemplate.resolve("starter.txt"), "Project starter")
        val runner = runner(fixture)

        val result = runner.runIsolated("api-task-seeded", general, "Find the answer")

        assertIs<AgentRunResult.Completed<String>>(result)
        val workspace = directory.resolve("data/workspaces/tasks/api-task-seeded")
        assertEquals("Work starter", Files.readString(workspace.resolve("work/starter.txt")))
        assertEquals("Project starter", Files.readString(workspace.resolve("project/starter.txt")))
    }

    @Test
    fun `headless run uses the prefixed conversation and normal delegate tools`() = runBlocking {
        val fixture = ToolCatalogFixture(directory)
        val runner = runner(fixture)

        val result = runner.runIsolated("api-task-example", general, "Find the answer")

        assertIs<AgentRunResult.Completed<String>>(result)
        assertEquals(
            ConversationId("api-task-example", "api-task-example"),
            fixture.runner.runIds.single().conversationId,
        )
        val toolNames = fixture.runner.registries.single().tools.map { it.name }.toSet()
        assertTrue(toolNames.containsAll(setOf("Read", "Task", "bash")))
    }

    private fun mcpServer(onClose: suspend () -> Unit = {}): CatalogMcpServer {
        val tool = ContextProbeTool("test__probe", "Connected")
        return CatalogMcpServer(
            listOf(ToolRegistration(tool.name, ToolAccess.SHARED) { listOf(tool) }),
            onClose = onClose,
        )
    }

    private fun runner(fixture: ToolCatalogFixture, subagents: SubagentRunner = fixture.runner) =
        HeadlessTaskRunner(
            fixture.config,
            fixture.catalogs,
            subagents,
            WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
            fixture.taskPersistence.sessions,
        )
}

package com.github.uncomplexco.sidekick.application.tools.subagents

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.fail
import ai.koog.agents.core.tools.validate
import ai.koog.serialization.typeToken
import com.github.uncomplexco.sidekick.application.agent.AgentRunResult
import com.github.uncomplexco.sidekick.application.agent.koog.RunId
import com.github.uncomplexco.sidekick.application.chat.SubagentProgress
import com.github.uncomplexco.sidekick.application.chat.SubagentStatus
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.core.Task
import com.github.uncomplexco.sidekick.application.core.TaskRecorder
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

interface SubagentRunner {
    suspend fun run(
        agentId: String,
        runId: RunId,
        subagentType: String,
        prompt: String,
        tools: ToolRegistry,
        conversation: ConversationContext,
        outputSchema: JsonObject? = null,
    ): AgentRunResult<String>
}

class TaskTool(
    private val runner: SubagentRunner,
    private val taskRecorder: TaskRecorder,
    private val ctx: TurnContext,
    private val activityReporter: TurnLifecycle,
    availableSubagents: List<Subagent>,
    private val onSubagentCompleted: (AgentUsageStats) -> Unit,
    private val bindTools: suspend (TurnContext) -> ToolRegistry,
    private val subagentOutput: TurnLifecycle? = activityReporter,
) :
    Tool<TaskTool.Args, TaskTool.Result>(
        argsType = typeToken<Args>(),
        resultType = typeToken<Result>(),
        name = TOOL_TASK,
        description = taskDescription(availableSubagents),
    ) {
    private val availableSubagentTypes = availableSubagents.map { it.name }.toSet()

    @Serializable
    data class Args(
        @property:LLMDescription("Short 3-5 word label for the task") val description: String,
        @property:LLMDescription("The task for the subagent to perform") val prompt: String,
        @property:LLMDescription(
            "The type of specialized agent to use for this task. Defaults to 'general'"
        )
        @SerialName("subagent_type")
        val subagentType: String = "general",
    )

    @Serializable data class Result(@SerialName("task_id") val taskId: String, val output: String)

    @Serializable
    private data class Failure(@SerialName("task_id") val taskId: String, val error: String)

    override suspend fun execute(args: Args): Result {
        val description = args.description.trim()
        val subagentType = args.subagentType.trim()

        validateTaskArgument(description, "description", TASK_DESCRIPTION_MAX_CHARS)
        validateTaskArgument(args.prompt, "prompt", TASK_PROMPT_MAX_CHARS)
        validateTaskArgument(subagentType, "subagent_type", null)
        validate(subagentType in availableSubagentTypes) { "Unknown subagent_type: $subagentType" }

        val agentId = "subagent-${UUID.randomUUID()}"
        val runId = RunId(ctx.conversation.conversationId, "task-${UUID.randomUUID()}")
        val task =
            taskRecorder.record(
                uid = runId.runId,
                sessionUid = runId.sessionId(agentId),
                projectId = null,
                description = description,
                subagentType = subagentType,
                prompt = args.prompt,
                startedAt = Instant.now(),
            )
        log.info("Recorded task {} in session {}", task.uid, task.sessionId)

        return try {
            Result(task.uid, runSubagent(task, agentId, runId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("Task {} failed", task.uid, e)
            fail(Json.encodeToString(Failure(task.uid, e.message ?: "Subagent failed")))
        }
    }

    private suspend fun runSubagent(task: Task, agentId: String, runId: RunId): String {
        activityReporter.progress("${task.subagentType} task - ${task.description}")
        val progress =
            SubagentProgress(agentId, task.description, task.subagentType, SubagentStatus.ACTIVE)

        try {
            subagentOutput?.reportSubagent(progress)
            val child = ctx.copy(turnId = task.uid)
            val result =
                runner.run(
                    agentId = agentId,
                    runId = runId,
                    subagentType = task.subagentType,
                    prompt = task.prompt,
                    tools = bindTools(child),
                    conversation = child.conversation,
                )
            onSubagentCompleted(result.usage)
            return when (result) {
                is AgentRunResult.Completed -> {
                    subagentOutput?.reportSubagent(progress.copy(status = SubagentStatus.COMPLETED))
                    result.output
                }
                is AgentRunResult.Failed -> throw result.cause
            }
        } catch (e: CancellationException) {
            subagentOutput?.reportSubagent(progress.copy(status = SubagentStatus.CANCELLED))
            throw e
        } catch (e: Exception) {
            subagentOutput?.reportSubagent(progress.copy(status = SubagentStatus.FAILED))
            throw e
        } finally {
            activityReporter.progress()
        }
    }

    private fun validateTaskArgument(
        value: String,
        name: String,
        maxChars: Int?,
    ) {
        validate(value.isNotBlank()) { "Task $name must not be blank" }
        validate(maxChars == null || value.length <= maxChars) {
            "Task $name must be at most $maxChars characters"
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(TaskTool::class.java)
        const val TOOL_TASK = "Task"
        const val TASK_DESCRIPTION_MAX_CHARS = 80
        const val TASK_PROMPT_MAX_CHARS = 10_000
    }
}

fun taskDescription(availableSubagents: List<Subagent>): String = buildString {
    appendLine(
        "Launch a subagent in a fresh context and return the task ID and the subagent's final answer."
    )
    appendLine()
    appendLine("Available agent types and the tools they have access to:")
    availableSubagents.forEach { subagent ->
        appendLine("  - ${subagent.name}: ${subagent.description}")
    }
}

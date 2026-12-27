package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.SubagentProgress
import com.github.uncomplexco.sidekick.application.chat.TodoProgress
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.methods.MethodsClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val PROCESSING_REACTION = "eyes"
private const val COMPLETED_REACTION = "white_check_mark"
private const val STATUS_RENEWAL_INTERVAL_MS = 8_000L

internal class SlackTurnLifecycle(
    private val client: MethodsClient,
    private val scope: SidekickCoroutineScope,
    private val channelId: String,
    private val threadTs: String,
) : TurnLifecycle {
    private class Activity(var renewal: Job? = null)

    private val statusLock = Any()
    private var activity: Activity? = null
    private val messages = SlackProgressMessages(client, channelId, threadTs, scope)

    override suspend fun begin() {
        synchronized(statusLock) {
            activity?.let { stopActivity(it) }
            activity = Activity()
            messages.begin()
        }
    }

    override fun progress(text: String?) {
        synchronized(statusLock) {
            val current = activity ?: return

            if (current.renewal == null) {
                val job = scope.launch {
                    while (isActive) {
                        delay(STATUS_RENEWAL_INTERVAL_MS)
                        synchronized(statusLock) {
                            if (activity === current && isActive) setStatus("processing")
                        }
                    }
                }
                current.renewal = job
                job.invokeOnCompletion {
                    synchronized(statusLock) {
                        if (activity === current) stopActivity(current)
                    }
                }
            }

            if (activity === current && current.renewal?.isActive == true) {
                setStatus("processing")
            }
        }
    }

    override suspend fun end() {
        synchronized(statusLock) {
            activity?.let { stopActivity(it) }
        }
    }

    override suspend fun reportStatus(text: String, key: String, refresh: (() -> String)?) {
        messages.report(text, key, refresh)
    }

    override suspend fun reportTodos(progress: TodoProgress, refresh: (() -> TodoProgress)?) {
        messages.reportTodos(progress, refresh)
    }

    override suspend fun reportSubagent(progress: SubagentProgress) {
        messages.reportSubagent(progress)
    }

    private fun stopActivity(current: Activity) {
        activity = null
        messages.end()
        current.renewal?.cancel()
        setStatus("active")
    }

    override suspend fun markProcessing(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = true)
    }

    override suspend fun markCompleted(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = false)
        updateReaction(event, COMPLETED_REACTION, add = true)
    }

    override suspend fun markFailed(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = false)
    }

    private fun setStatus(status: String) {
        runCatching {
                Loggers.SLACK.info(
                    "Updating Slack agent session status in {} thread {}: {}",
                    channelId,
                    threadTs,
                    status,
                )
                val response = client.agentsSessionsSetStatus { req ->
                    req.channelId(channelId)
                    req.threadTs(threadTs)
                    req.status(status)
                    req
                }
                if (!response.isOk) {
                    Loggers.SLACK.warn(
                        "Slack agent session status update failed: {}",
                        response.error,
                    )
                }
            }
            .onFailure { Loggers.SLACK.warn("Slack agent session status update failed", it) }
    }

    private fun updateReaction(event: ChatMessageEvent, reaction: String, add: Boolean) {
        runCatching {
                val response =
                    if (add) {
                        client.reactionsAdd { req ->
                            req.channel(event.channelId)
                            req.timestamp(event.message.id)
                            req.name(reaction)
                        }
                    } else {
                        client.reactionsRemove { req ->
                            req.channel(event.channelId)
                            req.timestamp(event.message.id)
                            req.name(reaction)
                        }
                    }

                if (!response.isOk) {
                    Loggers.SLACK.warn(
                        "Slack processing reaction update failed: {}",
                        response.error,
                    )
                }
            }
            .onFailure { Loggers.SLACK.warn("Slack processing reaction update failed", it) }
    }
}

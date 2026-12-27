package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.statusLine
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.methods.MethodsClient
import com.slack.api.methods.SlackApiException
import com.slack.api.model.block.Blocks.asBlocks
import com.slack.api.model.block.Blocks.context
import com.slack.api.model.block.Blocks.markdown
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.block.composition.BlockCompositions.markdownText
import com.slack.api.util.json.GsonFactory
import java.io.IOException
import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray

internal class SlackResponseDelivery(
    private val client: MethodsClient,
    private val renderer: ChatUiRenderer,
    private val channelId: String,
    private val threadTs: String?,
) : ResponseDelivery {
    override suspend fun deliver(
        response: AgentResponse,
        metadata: ResponseMetadata,
    ): PublishedMessage {
        val filePermalinks =
            response.attachments.mapNotNull { attachment ->
                try {
                    val response = client.filesUploadV2 { req ->
                        req.file(attachment.path.toFile())
                        req.filename(attachment.name)
                        req.title(attachment.name)
                    }
                    if (!response.isOk) {
                        Loggers.SLACK.warn(
                            "Slack reply attachment upload failed for {}: {}",
                            attachment.name,
                            response.error,
                        )
                        null
                    } else {
                        response.file?.permalink
                            ?: response.files.orEmpty().firstOrNull()?.permalink
                    }
                } catch (error: IOException) {
                    attachmentUploadFailure(attachment.name, error)
                } catch (error: SlackApiException) {
                    attachmentUploadFailure(attachment.name, error)
                }
            }

        val replyText =
            response.text.takeUnless {
                it.isBlank() || it.contains(SystemPromptBuilder.NO_REPLY_MARKER)
            }
        val text = (listOfNotNull(replyText) + filePermalinks).joinToString("\n")

        if (text.isBlank()) {
            val ts = Clock.System.now().toEpochMilliseconds()
            return PublishedMessage("no_reply:$ts", ts)
        }

        val parts = renderer.render("slack", text)
        val fallbackText = parts.joinToString("") { it.text ?: it.fallbackText }
        val gson = GsonFactory.createSnakeCase()
        val blocks =
            parts.flatMap { part ->
                part.payload?.get("blocks")?.jsonArray?.toList()
                    ?: if (part.text.isNullOrBlank()) emptyList()
                    else
                        Json.parseToJsonElement(gson.toJson(replyBlocks(part.text, null)))
                            .jsonArray
                            .toList()
            } +
                metadata
                    .statusLine()
                    ?.let { status ->
                        Json.parseToJsonElement(
                                gson.toJson(
                                    asBlocks(
                                        context { block ->
                                            block.elements(listOf(markdownText(status)))
                                        }
                                    )
                                )
                            )
                            .jsonArray
                            .toList()
                    }
                    .orEmpty()
        Loggers.SLACK.info("Posting Slack reply in {} with {} blocks", channelId, blocks.size)
        val postResponse = client.chatPostMessage { req ->
            req.channel(channelId)
            threadTs?.also { req.threadTs(it) }
            req.text(fallbackText)
            if (parts.any { it.payload != null }) {
                req.blocksAsString(JsonArray(blocks).toString())
            } else {
                req.blocks(replyBlocks(fallbackText, metadata.statusLine()))
            }
        }

        val response =
            if (postResponse.isOk) {
                postResponse
            } else {
                Loggers.SLACK.warn(
                    "Slack block post failed: {}; fallback to plain text",
                    postResponse.error,
                )
                client.chatPostMessage { req ->
                    req.channel(channelId)
                    threadTs?.also { req.threadTs(it) }
                    req.text(fallbackText)
                }
            }

        return PublishedMessage(response.ts, slackTsToMillis(response.ts))
    }
}

private fun attachmentUploadFailure(
    name: String,
    error: Throwable,
): String? {
    Loggers.SLACK.warn("Slack reply attachment upload failed for {}", name, error)
    return null
}

private fun replyBlocks(
    text: String,
    statusLine: String?,
): List<LayoutBlock> =
    asBlocks(markdown { it.text(text) }) +
        statusLine
            ?.let { asBlocks(context { block -> block.elements(listOf(markdownText(it))) }) }
            .orEmpty()

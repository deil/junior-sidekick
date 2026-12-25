package com.github.uncomplexco.sidekick.application.core

import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.utils.sanitizePathSegment
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

private val log = LoggerFactory.getLogger(Projects::class.java)

@Component
class Projects(
    private val projects: ProjectsRepository,
    private val platform: ChatPlatform,
) {
    suspend fun findOrDiscover(
        channelId: String,
        chat: ChatPlatformAdapter,
        channelDetails: ChatChannelDetails? = null,
    ): Project? {
        val uid = sanitizePathSegment(channelId)
        projects.findByUid(uid)?.let {
            return it
        }

        log.info("Discovering project for {} channel {}", platform, channelId)
        val details = channelDetails ?: chat.loadChannelDetails(channelId)
        val type =
            when (details?.visibility) {
                ChannelVisibility.PUBLIC -> ProjectType.PUBLIC
                ChannelVisibility.PRIVATE -> ProjectType.PRIVATE
                ChannelVisibility.DIRECT_MESSAGE -> ProjectType.DM
                null -> {
                    log.error(
                        "Project discovery failed for {} channel {}: missing details",
                        platform,
                        channelId,
                    )
                    return null
                }
            }
        val now = Instant.now()
        val project =
            Project(
                uid = uid,
                adapter = platform,
                name = details.name ?: uid,
                externalRefId = channelId,
                createdAt = now,
                type = type,
                channelKind = details.kind,
                isShared = details.isShared,
                channelDetailsUpdatedAt = now,
                chatWorkspaceId = details.workspaceId,
            )

        if (projects.addIfAbsent(project)) {
            log.info(
                "Registered project {} for {} channel {} type={}",
                uid,
                platform,
                channelId,
                type,
            )
        }
        return getByUid(uid)
    }

    fun getByUid(uid: String): Project =
        requireNotNull(projects.findByUid(uid)) { "Project not found: $uid" }

    fun getById(id: Long): Project =
        requireNotNull(projects.findById(id)) { "Project not found: $id" }
}

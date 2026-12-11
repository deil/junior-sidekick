package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.ports.ProjectsRepository

class InMemoryProjectsRepository : ProjectsRepository {
    private val projects = mutableMapOf<String, Project>()

    @Synchronized override fun isEmpty(): Boolean = projects.isEmpty()

    @Synchronized override fun findByUid(uid: String): Project? = projects[uid]

    @Synchronized
    override fun findById(id: Long): Project? = projects.values.firstOrNull { it.id == id }

    @Synchronized
    override fun findByName(
        adapter: ChatPlatform,
        workspaceId: String,
        name: String,
    ): List<Project> =
        projects.values.filter {
            it.adapter == adapter &&
                it.chatWorkspaceId == workspaceId &&
                it.name.equals(name, ignoreCase = true)
        }

    @Synchronized
    override fun addIfAbsent(project: Project): Boolean {
        if (
            project.uid in projects || projects.values.any { it.channelKey == project.channelKey }
        ) {
            return false
        }

        projects[project.uid] = project.copy(id = projects.size.toLong() + 1)
        return true
    }

    @Synchronized
    override fun updateChannelDetails(project: Project) {
        val existing = projects[project.uid] ?: return
        val updated =
            existing.copy(
                name = project.name,
                type = project.type,
                channelKind = project.channelKind,
                isShared = project.isShared,
                channelDetailsUpdatedAt = project.channelDetailsUpdatedAt,
                chatWorkspaceId = project.chatWorkspaceId,
            )
        check(projects.values.none { it.uid != project.uid && it.channelKey == updated.channelKey })
        projects[project.uid] = updated
    }

    @Synchronized
    override fun seedIfEmpty(projects: List<Project>): Boolean {
        if (this.projects.isNotEmpty()) return false
        check(projects.distinctBy { it.uid }.size == projects.size)
        check(projects.distinctBy { it.channelKey }.size == projects.size)

        projects.forEach { addIfAbsent(it) }
        return true
    }

    private val Project.channelKey
        get() = type to externalRefId
}

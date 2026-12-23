package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.ports.ProjectsRepository

class InMemoryProjectsRepository(
    private val projects: MutableMap<String, Project> = mutableMapOf()
) : ProjectsRepository {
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

    private val Project.channelKey
        get() = type to externalRefId
}

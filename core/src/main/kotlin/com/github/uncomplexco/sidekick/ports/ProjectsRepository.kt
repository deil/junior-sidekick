package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Project

interface ProjectsRepository {
    fun findByUid(uid: String): Project?

    fun findById(id: Long): Project?

    fun findByName(adapter: ChatPlatform, workspaceId: String, name: String): List<Project>

    fun addIfAbsent(project: Project): Boolean
}

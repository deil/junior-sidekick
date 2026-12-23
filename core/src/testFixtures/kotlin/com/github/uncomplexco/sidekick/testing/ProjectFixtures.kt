package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteConfiguration
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteProjectsRepository
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPathsFactory
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory

fun virtualPathsFactory(
    config: AgentConfig,
    platform: ChatPlatform,
): VirtualPathsFactory =
    VirtualPathsFactory(
        config,
        platform,
        WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
    )

fun projectsService(platform: ChatPlatform = ChatPlatform.SLACK): Projects =
    Projects(InMemoryProjectsRepository(), platform)

fun sqliteProjectsRepository(config: AgentConfig): SqliteProjectsRepository {
    val sqlite = SqliteConfiguration()
    return SqliteProjectsRepository(sqlite.sidekickJdbcClient(sqlite.sidekickDataSource(config)))
}

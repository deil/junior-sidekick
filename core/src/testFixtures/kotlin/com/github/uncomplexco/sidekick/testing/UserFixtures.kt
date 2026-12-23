package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteConfiguration
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteUsersRepository
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.core.User
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.ports.UsersRepository
import java.time.Instant

class NoOpUsersRepository : UsersRepository {
    override fun add(user: User) = Unit

    override fun findAllByIdpId(idpId: String): List<User> = emptyList()

    override fun findByChatId(chatId: String): User? = null

    override fun findByEmail(email: String): User? = null

    override fun updateLastSeenByChatId(chatId: String, lastSeenAt: Instant) = Unit

    override fun updateChatDetails(chatId: String, user: User) = Unit

    override fun linkIdpId(email: String, idpId: String, lastSeenAt: Instant) = Unit

    override fun updateEmailByIdpId(idpId: String, email: String, lastSeenAt: Instant) = Unit

    override fun linkChatId(email: String, user: User) = Unit
}

fun usersService(): UsersService = UsersService(InMemoryUsersRepository())

fun sqliteUsersRepository(config: AgentConfig): SqliteUsersRepository {
    val configuration = SqliteConfiguration()
    val source = configuration.sidekickDataSource(config)
    return SqliteUsersRepository(configuration.sidekickJdbcClient(source))
}

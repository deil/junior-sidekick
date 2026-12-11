package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.core.User
import com.github.uncomplexco.sidekick.ports.UsersRepository
import java.time.Instant

class InMemoryUsersRepository : UsersRepository {
    private val users = mutableListOf<User>()

    @Synchronized
    override fun add(user: User) {
        val updated = users + user.copy(id = users.size.toLong() + 1)
        replaceUsers(updated)
    }

    @Synchronized
    override fun findAllByIdpId(idpId: String): List<User> = users.filter { it.idpId == idpId }

    @Synchronized
    override fun findByChatId(chatId: String): User? = users.firstOrNull { it.chatId == chatId }

    @Synchronized
    override fun findByEmail(email: String): User? = users.firstOrNull { it.email == email }

    override fun updateLastSeenByChatId(chatId: String, lastSeenAt: Instant) =
        updateUsers({ it.chatId == chatId }) { it.copy(lastSeenAt = lastSeenAt) }

    override fun updateChatDetails(chatId: String, user: User) =
        updateUsers({ it.chatId == chatId }) { it.withChatDetails(user) }

    override fun linkIdpId(email: String, idpId: String, lastSeenAt: Instant) =
        updateUsers({ it.email == email }) { it.copy(idpId = idpId, lastSeenAt = lastSeenAt) }

    override fun updateEmailByIdpId(idpId: String, email: String, lastSeenAt: Instant) =
        updateUsers({ it.idpId == idpId }) { it.copy(email = email, lastSeenAt = lastSeenAt) }

    override fun linkChatId(email: String, user: User) =
        updateUsers({ it.email == email }) { it.withChatDetails(user).copy(chatId = user.chatId) }

    @Synchronized
    private fun updateUsers(matches: (User) -> Boolean, update: (User) -> User) =
        replaceUsers(users.map { if (matches(it)) update(it) else it })

    private fun replaceUsers(updated: List<User>) {
        val emails = updated.mapNotNull { it.email }
        val idpIds = updated.mapNotNull { it.idpId }
        check(emails.toSet().size == emails.size)
        check(idpIds.toSet().size == idpIds.size)

        users.clear()
        users.addAll(updated)
    }

    private fun User.withChatDetails(user: User): User =
        copy(
            lastSeenAt = user.lastSeenAt,
            chatWorkspaceId = user.chatWorkspaceId,
            isBot = user.isBot,
            isGuest = user.isGuest,
            chatDetailsUpdatedAt = user.chatDetailsUpdatedAt,
        )
}

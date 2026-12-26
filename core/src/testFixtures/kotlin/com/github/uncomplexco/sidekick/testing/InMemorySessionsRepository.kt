package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import java.time.Instant

class InMemorySessionsRepository(private val beforeFindByUid: (String) -> Unit = {}) :
    SessionsRepository {
    private val sessions = mutableMapOf<String, Session>()

    @Synchronized
    override fun insert(uid: String, projectId: Long?, startedAt: Instant): Session {
        check(uid !in sessions) { "Duplicate session UID: $uid" }

        val session = Session(sessions.size.toLong() + 1, uid, projectId, startedAt)
        sessions[uid] = session
        return session
    }

    @Synchronized
    override fun insertIfAbsent(uid: String, projectId: Long?, startedAt: Instant): Boolean {
        if (uid in sessions) return false

        insert(uid, projectId, startedAt)
        return true
    }

    override fun findByUid(uid: String): Session? {
        beforeFindByUid(uid)
        return synchronized(this) { sessions[uid] }
    }
}

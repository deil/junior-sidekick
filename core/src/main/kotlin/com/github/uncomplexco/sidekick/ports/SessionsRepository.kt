package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.core.Session
import java.time.Instant

interface SessionsRepository {
    fun findByUid(uid: String): Session?

    fun insert(uid: String, projectId: Long?, startedAt: Instant): Session

    fun insertIfAbsent(uid: String, projectId: Long?, startedAt: Instant): Boolean
}

package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.ports.SubscriptionsRepository

private val EXCLUSIVE_SOURCE_TYPES = setOf("slack:Thread", "discord:Thread", "discord:DM")

class InMemorySubscriptionsRepository(private val sessions: InMemorySessionsRepository) :
    SubscriptionsRepository {
    private val sessionUidsBySource = mutableMapOf<SubscriptionSource, MutableSet<String>>()

    @Synchronized
    override fun subscribe(sessionUid: String, source: SubscriptionSource): Boolean {
        check(sessions.findByUid(sessionUid) != null) { "Unknown session UID: $sessionUid" }
        val sessionUids = sessionUidsBySource.getOrPut(source) { mutableSetOf() }
        check(
            source.type !in EXCLUSIVE_SOURCE_TYPES ||
                sessionUids.isEmpty() ||
                sessionUid in sessionUids
        ) {
            "Source already has a subscription: $source"
        }

        return sessionUids.add(sessionUid)
    }

    @Synchronized
    override fun unsubscribe(sessionUid: String, source: SubscriptionSource): Boolean {
        val sessionUids = sessionUidsBySource[source] ?: return false
        val removed = sessionUids.remove(sessionUid)
        if (sessionUids.isEmpty()) sessionUidsBySource.remove(source)
        return removed
    }

    @Synchronized
    override fun findSessionUids(source: SubscriptionSource): Set<String> =
        sessionUidsBySource[source]?.toSet().orEmpty()
}

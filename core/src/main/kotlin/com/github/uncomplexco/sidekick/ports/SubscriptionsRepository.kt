package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.core.SubscriptionSource

interface SubscriptionsRepository {
    fun subscribe(sessionUid: String, source: SubscriptionSource): Boolean

    fun unsubscribe(sessionUid: String, source: SubscriptionSource): Boolean

    fun findSessionUids(source: SubscriptionSource): Set<String>
}

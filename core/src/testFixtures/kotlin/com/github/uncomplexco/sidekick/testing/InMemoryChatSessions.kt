package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.ports.TransactionRunner

class InMemoryChatSessions {
    val sessions = InMemorySessionsRepository()
    val subscriptions = InMemorySubscriptionsRepository(sessions)
    val chatSubscriptions = ChatSubscriptions(sessions, subscriptions, ImmediateTransactionRunner)
}

private object ImmediateTransactionRunner : TransactionRunner {
    override suspend fun <T : Any> inTransaction(operation: () -> T): T = operation()
}

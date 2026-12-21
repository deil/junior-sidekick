package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.turn.TurnAdmission
import com.github.uncomplexco.sidekick.ports.TransactionRunner

class InMemoryChatSessions {
    val sessions = InMemorySessionsRepository()
    val subscriptions = InMemorySubscriptionsRepository(sessions)
    val admission = TurnAdmission(sessions, subscriptions, ImmediateTransactionRunner)
}

private object ImmediateTransactionRunner : TransactionRunner {
    override suspend fun <T : Any> inTransaction(operation: () -> T): T = operation()
}

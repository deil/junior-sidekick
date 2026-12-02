package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.ports.TransactionRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
class SqliteTransactionRunner(private val sidekickTransactions: TransactionTemplate) :
    TransactionRunner {
    override suspend fun <T : Any> inTransaction(operation: () -> T): T =
        withContext(Dispatchers.IO) { requireNotNull(sidekickTransactions.execute { operation() }) }
}

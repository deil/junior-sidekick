package com.github.uncomplexco.sidekick.ports

interface TransactionRunner {
    suspend fun <T : Any> inTransaction(operation: () -> T): T
}

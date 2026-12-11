package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.adapters.files.FilesystemLegacyAutomationsReader
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteAutomationRunsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteAutomationsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteConfiguration
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteProjectsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteSessionsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteTransactionRunner
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Automation
import com.github.uncomplexco.sidekick.application.core.AutomationImporter
import com.github.uncomplexco.sidekick.application.core.AutomationService
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.scheduledTrigger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant

data class CommittedAutomationRun(
    val id: Long,
    val automationId: Long,
    val sessionId: Long,
    val startedAt: Instant,
    val finishedAt: Instant?,
)

class AutomationFixture(val config: AgentConfig, clock: Clock = Clock.systemUTC()) {
    private val configuration = SqliteConfiguration()
    private val source = configuration.sidekickDataSource(config)
    private val jdbc = configuration.sidekickJdbcClient(source)
    val projects =
        Projects(
            SqliteProjectsRepository(
                jdbc,
                configuration.sidekickTransactions(source),
            ),
            config,
            ChatPlatform.SLACK,
        )

    init {
        projects.register("C123", "C123")
        projects.register("C456", "C456")
    }

    val projectId = requireNotNull(projects.getByUid("C123").id)
    val otherProjectId = requireNotNull(projects.getByUid("C456").id)
    val repository =
        SqliteAutomationsRepository(
            jdbc,
            configuration.sidekickTransactions(source),
        )
    val sessions = SqliteSessionsRepository(jdbc)
    val automationRuns = SqliteAutomationRunsRepository(jdbc)
    val transactions = SqliteTransactionRunner(configuration.sidekickTransactions(source))
    val legacy = FilesystemLegacyAutomationsReader(config)
    val importer = AutomationImporter(repository, legacy, projects, clock)
    val service = AutomationService(repository, legacy, importer, projects, clock)

    fun committedSessions(): List<Session> =
        jdbc
            .sql("SELECT id, uid, project_id, started_at FROM sessions ORDER BY id")
            .query { row, _ ->
                Session(
                    id = row.getLong("id"),
                    uid = row.getString("uid"),
                    projectId = row.getLong("project_id").takeUnless { row.wasNull() },
                    startedAt = Instant.parse(row.getString("started_at")),
                )
            }
            .list()

    fun committedAutomationRuns(): List<CommittedAutomationRun> =
        jdbc
            .sql(
                "SELECT id, automation_id, session_id, started_at, finished_at FROM automation_runs ORDER BY id"
            )
            .query { row, _ ->
                CommittedAutomationRun(
                    id = row.getLong("id"),
                    automationId = row.getLong("automation_id"),
                    sessionId = row.getLong("session_id"),
                    startedAt = Instant.parse(row.getString("started_at")),
                    finishedAt = row.getString("finished_at")?.let(Instant::parse),
                )
            }
            .list()

    fun writeLegacy(projectUid: String, json: String, lastAllocatedUid: Int) {
        val root = config.stateDirectoryPath().resolve("slack/channels/$projectUid")
        Files.createDirectories(root)
        Files.writeString(root.resolve("jobs.jsonl"), json)
        Files.writeString(root.resolve("jobs-sequence"), "$lastAllocatedUid\n")
    }
}

fun automationFixture(root: Path, clock: Clock = Clock.systemUTC()): AutomationFixture =
    AutomationFixture(
        AgentConfig("Test", root.resolve("state").toString(), root.resolve("workspace").toString()),
        clock,
    )

fun testAutomation(uid: Int = 32, instructions: String = "Run the report"): Automation =
    Automation(
        id = uid.toLong(),
        projectId = 1L,
        uid = uid,
        name = "report",
        description = null,
        instructions = instructions,
        trigger = scheduledTrigger("0 9 * * *", "UTC"),
        enabled = true,
        lastRunAt = null,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

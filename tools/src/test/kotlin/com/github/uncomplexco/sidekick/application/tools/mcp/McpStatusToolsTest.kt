package com.github.uncomplexco.sidekick.application.tools.mcp

import ai.koog.agents.core.tools.Tool
import ai.koog.serialization.JSONObject
import ai.koog.serialization.JSONPrimitive
import com.github.uncomplexco.sidekick.application.agent.tools.ToolAccess
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.testing.CatalogMcpRegistry
import com.github.uncomplexco.sidekick.testing.CatalogMcpServer
import com.github.uncomplexco.sidekick.testing.ContextProbeTool
import com.github.uncomplexco.sidekick.testing.ToolCatalogFixture
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class McpStatusToolsTest {
    @TempDir lateinit var root: Path

    @ParameterizedTest(name = "get_mcp_status_{0} reports connected={1} to a delegate")
    @CsvSource("grafana, true", "linear, false")
    fun `bound MCP status reports whether the configured server is connected`(
        serverId: String,
        connected: Boolean,
    ) = runBlocking {
        val grafana =
            CatalogMcpServer(
                listOf(
                    ToolRegistration(
                        "mcp__grafana__list_datasources",
                        ToolAccess.ORCHESTRATOR_ONLY,
                    ) {
                        listOf(ContextProbeTool("mcp__grafana__list_datasources", "[]"))
                    }
                ),
                id = "grafana",
            )
        val config =
            McpToolsConfig().apply {
                servers = listOf(McpServerConfig(id = "grafana"), McpServerConfig(id = "linear"))
            }
        val fixture =
            ToolCatalogFixture(
                root,
                mcp = config,
                mcpServersRegistry = CatalogMcpRegistry { listOf(grafana) },
            )
        val context = fixture.execution()
        val catalog = fixture.catalogs.create(context.turn.conversation, null)
        val registry = catalog.bindDelegate(context)
        @Suppress("UNCHECKED_CAST")
        val tool = registry.getTool("get_mcp_status_$serverId") as Tool<JSONObject, JSONObject>

        val status = tool.execute(JSONObject(emptyMap()))

        assertEquals(
            JSONObject(
                mapOf(
                    "server_id" to JSONPrimitive(serverId),
                    "connected" to JSONPrimitive(connected),
                )
            ),
            status,
        )
    }
}

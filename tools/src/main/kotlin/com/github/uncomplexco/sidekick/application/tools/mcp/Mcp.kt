package com.github.uncomplexco.sidekick.application.tools.mcp

import ai.koog.agents.mcp.DefaultMcpToolDescriptorParser
import com.github.uncomplexco.sidekick.application.agent.tools.ToolAccess
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.utils.Loggers
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import java.net.URI
import java.net.http.HttpClient as JavaHttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

@Component
@ConfigurationProperties(prefix = "agent.mcp")
class McpToolsConfig {
    var servers: List<McpServerConfig> = emptyList()
    var oauth: McpOauthConfig = McpOauthConfig()
}

data class McpOauthConfig(var publicBaseUrl: String = "")

data class McpServerConfig(
    var id: String = "",
    var transport: String = "sse",
    var url: String = "",
    var command: String = "",
    var args: List<String> = emptyList(),
    var env: Map<String, String> = emptyMap(),
    var timeoutSeconds: Long = 30,
    var auth: String = "",
    var authHeader: McpAuthHeaderConfig = McpAuthHeaderConfig(),
    var defaultToolAccess: ToolAccess = ToolAccess.ORCHESTRATOR_ONLY,
    var toolAccess: Map<String, ToolAccess> = emptyMap(),
) {
    fun accessFor(toolName: String): ToolAccess = toolAccess[toolName] ?: defaultToolAccess
}

data class McpAuthHeaderConfig(var value: String = "")

interface McpServersRegistry {
    suspend fun connect(
        conversationId: ConversationId,
        userId: String?,
        workRoot: Path,
    ): List<ConnectedMcpServer>
}

interface ConnectedMcpServer {
    val id: String
    val tools: List<ToolRegistration<Path>>

    suspend fun close()
}

@Component
class DefaultMcpServersRegistry(
    private val config: McpToolsConfig,
    private val oauth: McpOAuthService,
) : McpServersRegistry {
    override suspend fun connect(
        conversationId: ConversationId,
        userId: String?,
        workRoot: Path,
    ): List<ConnectedMcpServer> =
        config.servers.mapNotNull { server ->
            runCatching { connect(server) }
                .onFailure { log.warn("Failed to connect MCP server {}", server.id, it) }
                .getOrNull()
        }

    private suspend fun connect(server: McpServerConfig): ConnectedMcpServer? =
        when (server.auth) {
            "oauth" -> {
                val accessToken = oauth.accessToken(server)
                if (accessToken == null) {
                    log.warn("MCP server {} requires OAuth", server.id)
                    null
                } else {
                    connect(server, authHeaderValue = "Bearer $accessToken")
                }
            }

            "header" -> {
                val authHeaderValue =
                    server.authHeader.value.takeIf { it.isNotBlank() }
                        ?: error("MCP server ${server.id} requires auth-header.value")
                connect(server, authHeaderValue)
            }

            else -> {
                connect(server, authHeaderValue = null)
            }
        }

    private suspend fun connect(
        server: McpServerConfig,
        authHeaderValue: String?,
    ): ConnectedMcpServer =
        when (server.transport) {
            "stdio" -> {
                stdioServer(server)
            }

            "sse" -> {
                httpServer(server, authHeaderValue) { client ->
                    SseClientTransport(client, server.url)
                }
            }

            "streamable-http" -> {
                httpServer(
                    server,
                    authHeaderValue,
                ) { client ->
                    client.mcpStreamableHttpTransport(server.url)
                }
            }

            else -> {
                error("Unsupported MCP transport for ${server.id}: ${server.transport}")
            }
        }

    private suspend fun stdioServer(server: McpServerConfig): ConnectedMcpServer {
        val processBuilder = ProcessBuilder(listOf(server.command) + server.args)
        processBuilder.environment().putAll(server.env)
        val process = processBuilder.start()
        val transport =
            StdioClientTransport(
                input = process.inputStream.asSource().buffered(),
                output = process.outputStream.asSink().buffered(),
            )
        return connectedServer(server, transport, process)
    }

    private suspend fun httpServer(
        server: McpServerConfig,
        authHeaderValue: String?,
        transportFactory: (HttpClient) -> Transport,
    ): ConnectedMcpServer {
        val httpClient = mcpHttpClient(server, authHeaderValue)
        val transport = transportFactory(httpClient)
        transport.onClose { httpClient.close() }
        try {
            return connectedServer(server, transport)
        } catch (error: Throwable) {
            if (server.transport == "sse") {
                logSseErrorResponse(server, authHeaderValue)
            }
            httpClient.close()
            throw error
        }
    }

    private fun logSseErrorResponse(
        server: McpServerConfig,
        authHeaderValue: String?,
    ) {
        runCatching {
                val requestBuilder =
                    HttpRequest.newBuilder(URI.create(server.url))
                        .timeout(Duration.ofSeconds(5))
                        .header("Accept", "text/event-stream")
                        .GET()
                authHeaderValue?.let { requestBuilder.header("Authorization", it) }

                val response =
                    JavaHttpClient.newHttpClient()
                        .send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
                if (!HttpStatusCode.fromValue(response.statusCode()).isSuccess()) {
                    log.warn(
                        "MCP SSE error response server={} url={} status={} body={}",
                        server.id,
                        server.url,
                        response.statusCode(),
                        response.body().take(MAX_ERROR_RESPONSE_LOG_LENGTH),
                    )
                }
            }
            .onFailure {
                log.warn(
                    "Failed to read MCP SSE error response server={} url={}",
                    server.id,
                    server.url,
                    it,
                )
            }
    }

    private suspend fun connectedServer(
        server: McpServerConfig,
        transport: Transport,
        process: Process? = null,
    ): ConnectedMcpServer {
        val client =
            Client(
                    clientInfo =
                        Implementation(
                            name = "sidekick",
                            version = "1.0.0",
                        ),
                    options = ClientOptions().apply { timeout = server.timeoutSeconds.seconds },
                )
                .apply { connect(transport) }
        val tools = toolRegistrations(server, client)
        return DefaultConnectedMcpServer(
            id = server.id,
            tools = tools,
            transport = transport,
            process = process,
        )
    }

    private suspend fun toolRegistrations(
        server: McpServerConfig,
        client: Client,
    ): List<ToolRegistration<Path>> {
        val tools = client.listTools().tools
        return tools.mapNotNull { tool ->
            if (shouldExcludeMcpTool(server.id, tool.name)) {
                log.warn("Excluding MCP tool {} from server {}", tool.name, server.id)
                return@mapNotNull null
            }

            runCatching {
                    val descriptor =
                        prepareMcpToolDescriptor(
                            tool.name,
                            DefaultMcpToolDescriptorParser.parse(tool),
                        )
                    ToolRegistration<Path>(
                        id = "mcp__${server.id}__${descriptor.name}",
                        access = server.accessFor(tool.name),
                    ) { workRoot ->
                        listOf(
                            McpServerTool(
                                client = client,
                                originalToolName = tool.name,
                                descriptor =
                                    descriptor.copy(name = "mcp__${server.id}__${descriptor.name}"),
                                workRoot = workRoot,
                            )
                        )
                    }
                }
                .onFailure {
                    log.warn(
                        "Ignoring invalid MCP tool {} from server {}",
                        tool.name,
                        server.id,
                        it,
                    )
                }
                .getOrNull()
        }
    }

    companion object {
        private const val MAX_ERROR_RESPONSE_LOG_LENGTH = 4000
        private val log = Loggers.MCP
    }
}

internal fun mcpHttpClient(
    server: McpServerConfig,
    authHeaderValue: String?,
): HttpClient =
    HttpClient(CIO) {
        install(ContentEncoding) {
            gzip()
            deflate()
        }
        install(SSE)
        install(HttpTimeout) {
            requestTimeoutMillis = server.timeoutSeconds.seconds.inWholeMilliseconds
            socketTimeoutMillis = server.timeoutSeconds.seconds.inWholeMilliseconds
        }
        authHeaderValue?.let { headerValue ->
            defaultRequest { header("Authorization", headerValue) }
        }
    }

private class DefaultConnectedMcpServer(
    override val id: String,
    override val tools: List<ToolRegistration<Path>>,
    private val transport: Transport,
    private val process: Process? = null,
) : ConnectedMcpServer {
    override suspend fun close() {
        transport.close()
        process?.destroy()
    }
}

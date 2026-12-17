package com.ashotn.opencode.relay.api.mcp

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.*
import com.ashotn.opencode.relay.util.JetBrainsMcpStatus
import com.ashotn.opencode.relay.util.getObjectOrNull
import com.ashotn.opencode.relay.util.getStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.net.URI

internal class JetBrainsMcpClient(
    private val scope: CoroutineScope,
    private val onDisconnected: () -> Unit,
    private val transport: OpenCodeHttpTransport = OpenCodeHttpTransport(),
) {
    private var bridge: JetBrainsMcpBridge? = null
    private var connection: OpenCodeConnection? = null
    private var endpoint: String? = null

    suspend fun sync(next: OpenCodeConnection?, status: JetBrainsMcpStatus, enabled: Boolean): ApiResult<String?> {
        if (!enabled || next == null || !next.url.isLoopback()) {
            clear()
            return ApiResult.Success(null)
        }

        val available = status as? JetBrainsMcpStatus.Available
        if (available?.enabled != true || available.streamUrl == null) {
            clear()
            val message = when {
                available == null -> "JetBrains MCP is unavailable in this IDE."
                !available.enabled -> "Enable JetBrains MCP Server to give OpenCode IDE tools."
                else -> "Automatic JetBrains MCP requires an IDE with Streamable HTTP support."
            }
            return ApiResult.Success(message)
        }

        val url = URI(available.streamUrl)

        val current = connection
        if (current?.url != next.url ||
            current.pid != next.pid ||
            current.directory != next.directory ||
            current.authorizationHeader != next.authorizationHeader ||
            endpoint != available.streamUrl
        ) {
            clear()
        }

        val api = Endpoints.config(next.directory)
        val result = runInterruptible {
            transport.get(next.url.resolve(api.path), next.authorizationHeader)
                .flatMap { transport.parseJsonElement(it) }
        }.withParseContext(api)
        if (result is ApiResult.Failure) return result

        val documents = (result as ApiResult.Success).value
        if (!documents.isJsonArray) return ApiResult.Failure(ApiError.ParseError("Invalid configuration documents"))

        val endpoints = listOfNotNull(url, available.sseUrl?.let(::URI))
        val manual = documents.asJsonArray.flatMap { document ->
            document.asJsonObject.getObjectOrNull("info")?.getObjectOrNull("mcp")
                ?.getObjectOrNull("servers")?.entrySet().orEmpty()
        }.any { (name, config) ->
            if (name == "relay_jetbrains") return@any true

            val manualUrl = config.asJsonObject.getStringOrNull("url") ?: return@any false
            endpoints.any { matchesEndpoint(manualUrl, it) }
        }

        if (manual) {
            clear()
            return ApiResult.Success(null)
        }

        if (bridge?.isConnected == true) return ApiResult.Success(null)

        clear()
        val pending = JetBrainsMcpBridge(scope, next, url, onDisconnected)
        bridge = pending
        connection = next
        endpoint = available.streamUrl

        return try {
            pending.start()
            ApiResult.Success(null)
        } catch (e: TimeoutCancellationException) {
            clear()
            ApiResult.Failure(ApiError.NetworkError("JetBrains MCP connection timed out", e))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { clear() }
            throw e
        } catch (e: Exception) {
            clear()
            ApiResult.Failure(ApiError.NetworkError("Unable to connect JetBrains MCP", e))
        }
    }

    suspend fun clear() {
        bridge?.close()
        bridge = null
        connection = null
        endpoint = null
    }

    private fun matchesEndpoint(value: String, expected: URI): Boolean = runCatching {
        val actual = URI(value)
        actual.isLoopback() &&
                actual.scheme.equals(expected.scheme, ignoreCase = true) &&
                actual.port == expected.port &&
                actual.path.trimEnd('/') == expected.path.trimEnd('/')
    }.getOrDefault(false)

    private fun URI.isLoopback(): Boolean = host?.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")
}

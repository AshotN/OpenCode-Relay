package com.ashotn.opencode.relay.api.mcp

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.util.getObjectOrNull
import com.ashotn.opencode.relay.util.getStringOrNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/** Forwards JSON-RPC unchanged; OpenCode owns same-name stacking and socket-scoped tool lifetime. */
internal class JetBrainsMcpBridge(
    scope: CoroutineScope,
    connection: OpenCodeConnection,
    private val endpoint: URI,
    private val onDisconnected: () -> Unit,
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private val bodies = ConcurrentHashMap.newKeySet<InputStream>()
    private val sending = Mutex()
    private val ready = CompletableDeferred<Unit>()
    private var socket: WebSocket? = null

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var protocolVersion: String? = null

    @Volatile
    private var closing = false

    private val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        try {
            forwardMessages(connection)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ready.completeExceptionally(IOException("JetBrains MCP bridge failed", e))
        } finally {
            val wasReady = ready.isCompleted && !ready.isCancelled
            ready.completeExceptionally(IOException("JetBrains MCP bridge closed"))
            if (!closing && wasReady) onDisconnected()
        }
    }

    val isConnected: Boolean get() = job.isActive && ready.isCompleted && !ready.isCancelled

    suspend fun start() {
        job.start()
        withTimeout(10.seconds) { ready.await() }
    }

    suspend fun close() {
        closing = true
        socket?.abort()
        bodies.forEach { runCatching { it.close() } }
        job.cancelAndJoin()
        http.shutdownNow()
    }

    private suspend fun forwardMessages(connection: OpenCodeConnection) = coroutineScope {
        try {
            socket = connectNative(connection)
            var initialized = false
            for (text in incoming) {
                val message = jsonRpc(text)
                if (!initialized) {
                    post(text, message, connection.directory)
                    if (message.getStringOrNull("method") == "notifications/initialized") {
                        initialized = true
                        launch { listen(connection.directory) }
                    }
                } else {
                    launch { post(text, message, connection.directory) }
                }
            }
        } finally {
            closeTransports(connection.directory)
        }
    }

    private suspend fun connectNative(connection: OpenCodeConnection): WebSocket {
        val api = Endpoints.clientMcp(connection.directory)
        val address = connection.url.resolve(api.path).toString()
            .replaceFirst("http://", "ws://").replaceFirst("https://", "wss://")

        return http.newWebSocketBuilder().apply {
            connection.authorizationHeader?.let { header("Authorization", it) }
        }.buildAsync(URI(address), object : WebSocket.Listener {
            private val text = StringBuilder()

            override fun onOpen(webSocket: WebSocket) {
                webSocket.request(1)
            }

            override fun onText(
                webSocket: WebSocket,
                data: CharSequence,
                last: Boolean
            ): CompletionStage<*>? {
                text.append(data)
                if (last) {
                    incoming.trySend(text.toString())
                    text.setLength(0)
                }
                webSocket.request(1)
                return null
            }

            override fun onClose(
                webSocket: WebSocket,
                statusCode: Int,
                reason: String
            ): CompletionStage<*>? {
                incoming.close(IOException("Native MCP socket closed"))
                return null
            }

            override fun onError(webSocket: WebSocket, error: Throwable) {
                incoming.close(IOException("Native MCP socket failed"))
            }
        }).await()
    }

    private suspend fun closeTransports(directory: String) = withContext(NonCancellable + Dispatchers.IO) {
        socket?.abort()
        bodies.forEach { runCatching { it.close() } }
        if (sessionId != null) runCatching {
            http.send(
                request(directory).timeout(Duration.ofSeconds(1)).DELETE().build(),
                HttpResponse.BodyHandlers.discarding()
            )
        }
        http.shutdownNow()
    }

    private fun request(directory: String): HttpRequest.Builder = HttpRequest.newBuilder(endpoint)
        .header("Accept", "application/json, text/event-stream")
        // JetBrains accepts file URIs; ASCII avoids the JDK replacing Unicode header characters.
        .header("IJ_MCP_SERVER_PROJECT_PATH", Path.of(directory).toUri().toASCIIString())
        .apply {
            sessionId?.let { header("Mcp-Session-Id", it) }
            protocolVersion?.let { header("MCP-Protocol-Version", it) }
        }

    private suspend fun send(request: HttpRequest): HttpResponse<InputStream> = runInterruptible {
        http.send(request, HttpResponse.BodyHandlers.ofInputStream()).also { bodies.add(it.body()) }
    }

    private suspend fun post(text: String, message: JsonObject, directory: String) {
        val response = send(
            request(directory).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(text, Charsets.UTF_8)).build()
        )
        if (message.getStringOrNull("method") == "initialize") {
            sessionId = response.headers().firstValue("Mcp-Session-Id").orElse(null)
        }
        consume(response, message)
    }

    private suspend fun listen(directory: String) {
        val response = send(request(directory).GET().build())
        if (response.statusCode() == 405) {
            bodies.remove(response.body())
            runInterruptible { response.body().close() }
            return
        }
        consume(response, null)
        throw IOException("JetBrains MCP event stream ended")
    }

    private suspend fun consume(response: HttpResponse<InputStream>, request: JsonObject?) {
        val body = response.body()
        try {
            check(response.statusCode() in 200..299) { "JetBrains MCP HTTP request failed" }
            if (response.statusCode() in setOf(202, 204)) {
                check(request?.isRequest() != true) { "Missing MCP response" }
                return
            }
            body.bufferedReader(Charsets.UTF_8).use { reader ->
                val type = response.headers().firstValue("Content-Type").orElse(null).orEmpty()
                if (type.startsWith("application/json")) {
                    forward(runInterruptible { reader.readText() }, request)
                } else {
                    check(type.startsWith("text/event-stream")) { "Unexpected MCP content type" }
                    val data = mutableListOf<String>()
                    var event: String? = null
                    while (true) {
                        val line = runInterruptible { reader.readLine() } ?: break
                        if (line.isEmpty()) {
                            val text = data.joinToString("\n")
                            val done =
                                text.isNotBlank() && (event == null || event == "message") && forward(text, request)
                            data.clear()
                            event = null
                            if (done) return
                        } else if (line.startsWith("data:")) data.add(line.substring(5).removePrefix(" "))
                        else if (line.startsWith("event:")) event = line.substring(6).trim()
                    }
                    check(request?.isRequest() != true) { "MCP stream ended before its response" }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                bodies.remove(body)
                body.close()
            }
        }
    }

    private suspend fun forward(text: String, request: JsonObject?): Boolean {
        val message = jsonRpc(text)
        val response = request?.get("id") != null && request.get("id") == message.get("id") &&
                (message.has("result") || message.has("error"))
        if (response && request.getStringOrNull("method") == "initialize") {
            protocolVersion = message.getObjectOrNull("result")?.getStringOrNull("protocolVersion")
        }
        sending.withLock { checkNotNull(socket).sendText(text, true).await() }
        if (response && request.getStringOrNull("method") == "tools/list") {
            check(message.getObjectOrNull("result")?.get("tools")?.isJsonArray == true) { "MCP tool discovery failed" }
            ready.complete(Unit)
        }
        return response
    }

    private fun jsonRpc(text: String): JsonObject = JsonParser.parseString(text).asJsonObject.also {
        require(it.getStringOrNull("jsonrpc") == "2.0") { "Invalid MCP message" }
    }

    private fun JsonObject.isRequest(): Boolean = has("method") && has("id")
}

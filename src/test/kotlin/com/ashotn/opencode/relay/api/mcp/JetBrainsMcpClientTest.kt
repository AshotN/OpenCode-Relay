package com.ashotn.opencode.relay.api.mcp

import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.util.JetBrainsMcpStatus
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class JetBrainsMcpClientTest {
    @Test
    fun `startup timeout returns failure and closes the bridge`() = withTestServer { ide, port ->
        ClientMcpFixture().use { native ->
            runBlocking {
                val release = CountDownLatch(1)
                ide.createContext("/stream") { exchange ->
                    exchange.responseHeaders.add("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.write(": keepalive\n\n".toByteArray())
                    exchange.responseBody.flush()
                    release.await(15, TimeUnit.SECONDS)
                    exchange.close()
                }
                val client = JetBrainsMcpClient(this, {})
                try {
                    val status = JetBrainsMcpStatus.Available(true, port, null, "http://127.0.0.1:$port/stream")
                    val result = assertIs<ApiResult.Failure>(client.sync(native.connection(), status, true))
                    val error = assertIs<ApiError.NetworkError>(result.error)
                    assertIs<TimeoutCancellationException>(error.cause)
                    withTimeout(5.seconds) {
                        while (!native.peers.single().closed) delay(10.milliseconds)
                    }
                } finally {
                    release.countDown()
                    client.clear()
                }
            }
        }
    }

    @Test
    fun `manual endpoints including disabled entries win without keyword matching or native writes`() = runBlocking {
        ClientMcpFixture().use { native ->
            val client = JetBrainsMcpClient(this, {})
            val connection = native.connection()
            val ide =
                JetBrainsMcpStatus.Available(true, 64342, "http://127.0.0.1:64342/sse", "http://127.0.0.1:64342/stream")
            for (url in listOf("http://localhost:64342/stream/", "http://localhost:64342/sse")) {
                native.documents =
                    """[{"type":"document","info":{"mcp":{"servers":{"my_ide":{"type":"remote","url":"$url","disabled":true}}}}}]"""
                assertEquals(ApiResult.Success(null), client.sync(connection, ide, true))
                assertTrue(native.peers.isEmpty())
            }
            native.documents = "{}"
            assertIs<ApiResult.Failure>(client.sync(connection, ide, true))
            assertTrue(native.requests.all { it.startsWith("GET /api/config?") && it.endsWith("Basic fixture") })
            assertTrue(native.requests.all {
                URLDecoder.decode(it, Charsets.UTF_8).contains("location[directory]=${connection.directory}")
            })
            client.clear()
        }
    }

    @Test
    fun `bridges initialization SSE schemas and bidirectional messages without changing payloads or leaking auth`() =
        withTestServer { ideServer, port ->
            ClientMcpFixture().use { native ->
                runBlocking {
                    val received = java.util.concurrent.LinkedBlockingQueue<com.google.gson.JsonObject>()
                    val headers = java.util.concurrent.CopyOnWriteArrayList<List<String?>>()
                    val fail = java.util.concurrent.atomic.AtomicBoolean()
                    val terminatedSessions = AtomicInteger()
                    val toolResult = """{"content":[{"type":"text","text":"tool result"}],"structuredContent":{"arbitrary":[1,2]},"_meta":{"custom":"preserved"}}"""
                    ideServer.createContext("/stream") { exchange ->
                        headers.add(
                            listOf(
                                exchange.requestHeaders.getFirst("Authorization"),
                                exchange.requestHeaders.getFirst("IJ_MCP_SERVER_PROJECT_PATH"),
                                exchange.requestHeaders.getFirst("Mcp-Session-Id"),
                                exchange.requestHeaders.getFirst("MCP-Protocol-Version")
                            )
                        )
                        if (exchange.requestMethod == "DELETE") {
                            terminatedSessions.incrementAndGet()
                            exchange.sendResponseHeaders(204, -1); exchange.close()
                        } else if (exchange.requestMethod == "GET") {
                            exchange.sendResponseHeaders(405, -1); exchange.close()
                        } else {
                            val text = exchange.requestBody.bufferedReader().use { it.readText() }
                            val message = JsonParser.parseString(text).asJsonObject
                            received.add(message)
                            val method = message.get("method")?.asString
                            if (fail.get()) {
                                exchange.sendResponseHeaders(500, -1); exchange.close(); return@createContext
                            }
                            val id = message.get("id")
                            val result = when (method) {
                                "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"ide","version":"1"}}"""
                                "tools/list" -> """{"tools":[{"name":"example","description":"unchanged","inputSchema":{"type":"object","properties":{"value":{"type":"string"}},"x-extension":true}}]}"""
                                "tools/call" -> toolResult
                                else -> null
                            }
                            if (result == null) exchange.sendResponseHeaders(202, -1)
                            else {
                                exchange.responseHeaders.add("Mcp-Session-Id", "session-one")
                                val response = """{"jsonrpc":"2.0","id":$id,"result":$result}"""
                                val sse = method == "tools/list"
                                val bytes =
                                    (if (sse) "event: message\ndata: \n\n: keepalive\n\nevent: ping\ndata: not-json\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":\"roots\",\"method\":\"roots/list\"}\n\nevent: message\ndata: $response\n\n" else response).toByteArray()
                                exchange.responseHeaders.add(
                                    "Content-Type",
                                    if (sse) "text/event-stream" else "application/json"
                                )
                                exchange.sendResponseHeaders(200, bytes.size.toLong())
                                exchange.responseBody.use { it.write(bytes) }
                            }
                            exchange.close()
                        }
                    }
                    val disconnects = AtomicInteger()
                    val client = JetBrainsMcpClient(this, { disconnects.incrementAndGet() })
                    try {
                        native.documents =
                            """[{"type":"document","info":{"mcp":{"servers":{"jetbrains_docs":{"type":"remote","url":"http://localhost:7000/docs"}}}}}]"""
                        val ide = JetBrainsMcpStatus.Available(true, port, null, "http://127.0.0.1:$port/stream")
                        assertEquals(ApiResult.Success(null), client.sync(native.connection(), ide, true))
                        val peer = native.peers.single()
                        assertTrue(peer.ready.await(5, TimeUnit.SECONDS))
                        assertTrue(
                            peer.catalog!!.getAsJsonObject("result").getAsJsonArray("tools")[0].asJsonObject
                                .getAsJsonObject("inputSchema").get("x-extension").asBoolean
                        )
                        assertEquals("roots/list", peer.next().get("method").asString)
                        peer.send("""{"jsonrpc":"2.0","id":"roots","result":{"roots":[{"uri":"file:///work/project"}]}}""")
                        peer.send("""{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"example","arguments":{"value":"hello"},"_meta":{"extra":"unchanged"}}}""")
                        assertEquals(JsonParser.parseString(toolResult), peer.next().getAsJsonObject("result"))

                        assertEquals(ApiResult.Success(null), client.sync(native.connection(), ide, true))
                        assertEquals(1, native.peers.size)
                        val socket = native.requests.single { it.startsWith("GET /api/experimental/client-mcp?") }
                        assertTrue(socket.endsWith("Basic fixture"))
                        assertTrue(URLDecoder.decode(socket, Charsets.UTF_8).contains(
                            "location[directory]=${native.connection().directory}&name=relay_jetbrains "
                        ))
                        assertEquals(0, disconnects.get())
                        assertTrue(native.requests.none { it.startsWith("PUT") || it.startsWith("DELETE") })
                        headers.forEachIndexed { index, values ->
                            assertNull(values[0])
                            assertEquals(
                                native.connection().directory,
                                java.nio.file.Path.of(java.net.URI(values[1]!!)).toString()
                            )
                            if (index > 0) {
                                assertEquals("session-one", values[2])
                                assertEquals("2025-11-25", values[3])
                            }
                        }
                        assertTrue(received.any { it.get("id")?.asString == "roots" && it.has("result") })
                        assertEquals("unchanged", received.first { it.get("method")?.asString == "tools/call" }
                            .getAsJsonObject("params").getAsJsonObject("_meta").get("extra").asString)
                        fail.set(true)
                        peer.send("""{"jsonrpc":"2.0","id":99,"method":"tools/call","params":{}}""")
                        withTimeout(5.seconds) {
                            while (disconnects.get() == 0 || !peer.closed) delay(10.milliseconds)
                        }
                        assertEquals(1, disconnects.get())
                        assertEquals(1, terminatedSessions.get())
                    } finally {
                        client.clear()
                    }
                }
            }
        }
}

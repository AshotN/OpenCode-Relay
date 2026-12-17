package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenCodeEventClientTest {
    @Test
    fun `OpenCode events preserve data for all sessions locations and event types`() {
        withTestServer { server, port ->
            val requests = CopyOnWriteArrayList<String>()
            server.createContext("/api/event") { exchange ->
                requests.add("${exchange.requestMethod} ${exchange.requestURI} ${exchange.requestHeaders.getFirst("Authorization")}")
                val body = """
                    : heartbeat

                    data: {"type":"server.connected","data":{}}

                    data: {"type":"session.moved","location":{"directory":"/project"},"data":{"sessionID":"other","location":{"directory":"/destination"}}}

                    data: {"type":"rpc.example.custom","location":{"directory":"/other"},"data":{"value":7}}

                    data: {"type":"session.execution.succeeded","properties":{"sessionID":"selected"}}

                    data: not JSON

                    data: {"type":"session.renamed",
                    data: "location":{"directory":"/project"},"data":{"sessionID":"selected","title":"Renamed"}}

                """.trimIndent() + "\n\n"
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }

            val client = OpenCodeEventClient({ ApiResult.Success(connection(port, "Basic test")) })
            val events = runBlocking {
                withTimeout(5_000) { client.events().take(4).toList() }
            }
            assertEquals(
                listOf("server.connected", "session.moved", "rpc.example.custom", "session.renamed"),
                events.map { it.type })
            assertEquals("other", events[1].data.get("sessionID").asString)
            assertEquals("/destination", events[1].movedDirectory)
            assertTrue(events[1].isForDirectory("/project/child/.."))
            assertFalse(events[2].isForDirectory("/project"))
            assertEquals(7, events[2].data.get("value").asInt)
            assertEquals("Renamed", events[3].data.get("title").asString)
            assertEquals(listOf("GET /api/event Basic test"), requests)
        }
    }

    @Test
    fun `reconnect rediscovers the service and its credentials`() {
        withTestServer { oldServer, oldPort ->
            withTestServer { newServer, newPort ->
                val requests = CopyOnWriteArrayList<String>()
                for ((server, name) in listOf(oldServer to "old", newServer to "new")) {
                    server.createContext("/api/event") { exchange ->
                        requests.add("$name ${exchange.requestHeaders.getFirst("Authorization")}")
                        val bytes = "data: {\"type\":\"server.connected\",\"data\":{}}\n\n".toByteArray()
                        exchange.responseHeaders.add("Content-Type", "text/event-stream")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                }
                val connections = ConcurrentLinkedQueue(listOf(connection(oldPort, "Basic old"), connection(newPort, "Basic new")))
                val client = OpenCodeEventClient({ ApiResult.Success(connections.poll()) })
                runBlocking {
                    withTimeout(5_000) { client.events().take(2).toList() }
                }
                assertEquals(listOf("old Basic old", "new Basic new"), requests)
            }
        }
    }

    private fun connection(port: Int, auth: String) =
        OpenCodeConnection(URI("http://127.0.0.1:$port"), port.toLong(), "2.1.4", "/project", auth)
}

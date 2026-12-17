package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SessionPageReadTest {
    @Test
    fun `all projects omits directory for both root and child reads`() {
        withTestServer { server, port ->
            val queries = CopyOnWriteArrayList<Map<String, String>>()
            server.createContext("/api/session") { exchange ->
                queries.add(parameters(exchange.requestURI.rawQuery))
                val bytes = page(emptyList(), null).toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val client = SessionApiClient()
            val connection = connection(port, "/here")
            client.listSessions(connection, allProjects = true)
            client.hasChildSessions(connection, "parent", allProjects = true)
            client.listChildSessions(connection, "parent", allProjects = true)

            assertTrue(queries.all { "directory" !in it })
            assertEquals(listOf("null", "parent", "parent"), queries.map { it["parentID"] })
        }
    }

    @Test
    fun `reads only the latest 50 roots for the current project`() {
        withTestServer { server, port ->
            val directory = "/work/project +#?&/Café"
            server.createContext("/api/session") { exchange ->
                assertEquals("GET", exchange.requestMethod)
                assertEquals("Basic native-test", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals(
                    mapOf("directory" to directory, "parentID" to "null", "limit" to "50", "order" to "desc"),
                    parameters(exchange.requestURI.rawQuery),
                )
                val body = """{"data":[
                    {"id":"ses_1","title":"First","location":{"directory":"$directory"}}
                ],"cursor":{"next":"older"}}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().listSessions(connection(port, directory))
            assertEquals(ApiResult.Success(listOf(SessionListItem("ses_1", "First", directory))), result)
        }
    }

    @Test
    fun `child probe checks one result without following the cursor`() {
        withTestServer { server, port ->
            val requests = CopyOnWriteArrayList<String>()
            server.createContext("/api/session") { exchange ->
                requests.add(exchange.requestURI.rawQuery)
                assertEquals("Basic native-test", exchange.requestHeaders.getFirst("Authorization"))
                val body = page(listOf(item("child", "/work", "parent")), "unused").toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().hasChildSessions(connection(port, "/work"), "parent")
            assertEquals(ApiResult.Success(true), result)
            assertEquals(
                mapOf("directory" to "/work", "parentID" to "parent", "limit" to "1", "order" to "desc"),
                parameters(requests.single()),
            )
        }
    }

    @Test
    fun `all direct child pages preserve native order deduplicate and read terminal empty page`() {
        withTestServer { server, port ->
            val directory = "/work/project"
            val parent = "parent /+#?&Café"
            val requests = CopyOnWriteArrayList<Map<String, String>>()
            server.createContext("/api/session") { exchange ->
                val query = parameters(exchange.requestURI.rawQuery)
                requests.add(query)
                val body = when (query["cursor"]) {
                    null -> page(listOf(item("z", directory, parent, "explore")), "next /+&")
                    "next /+&" -> page(listOf(
                        item("z", directory, parent),
                        item("a", directory, parent, "custom-reviewer"),
                    ), "end /+")
                    else -> page(emptyList(), null)
                }.toByteArray()
                val authorized = exchange.requestHeaders.getFirst("Authorization") == "Basic native-test"
                exchange.sendResponseHeaders(if (authorized) 200 else 401, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val result = SessionApiClient().listChildSessions(connection(port, directory), parent)
            assertEquals(ApiResult.Success(listOf(
                SessionListItem("z", null, directory, parentID = parent, agent = "explore"),
                SessionListItem("a", null, directory, parentID = parent, agent = "custom-reviewer"),
            )), result)
            assertEquals(listOf(null, "next /+&", "end /+"), requests.map { it["cursor"] })
            assertTrue(requests.all { it["limit"] == "50" && it["directory"] == directory && it["parentID"] == parent })
            assertEquals("desc", requests.first()["order"])
        }
    }

    @Test
    fun `a repeated cursor fails the read instead of returning a partial branch`() {
        withTestServer { server, port ->
            val cursors = ConcurrentLinkedQueue(listOf("a", "b", "a"))
            server.createContext("/api/session") { exchange ->
                val body = page(listOf(item("child", "/work", "parent")), cursors.poll()).toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().listChildSessions(connection(port, "/work"), "parent")
            assertIs<ApiError.ParseError>(assertIs<ApiResult.Failure>(result).error)
        }
    }

    @Test
    fun `rejects children belonging to another parent`() {
        withTestServer { server, port ->
            server.createContext("/api/session") { exchange ->
                val body = page(listOf(item("child", "/work", "other")), null).toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().listChildSessions(connection(port, "/work"), "parent")
            val failure = assertIs<ApiResult.Failure>(result)
            assertTrue(assertIs<ApiError.ParseError>(failure.error).message.startsWith("GET /api/session?"))
        }
    }

    @Test
    fun `ancestor lookup returns the requested session even outside the current project`() {
        withTestServer { server, port ->
            val response = AtomicReference("""{"data":${item("child", "/other", "parent")}}""")
            server.createContext("/api/session/") { exchange ->
                assertEquals("/api/session/child", exchange.requestURI.toString())
                assertEquals("Basic native-test", exchange.requestHeaders.getFirst("Authorization"))
                val body = response.get().toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val client = SessionApiClient()
            val connection = connection(port, "/work")
            val child = SessionListItem("child", null, "/other", parentID = "parent")
            assertEquals(ApiResult.Success(child), client.getSession(connection, "child"))

            response.set("""{"data":${item("another-id", "/other", "parent")}}""")
            val failure = assertIs<ApiResult.Failure>(client.getSession(connection, "child"))
            assertIs<ApiError.ParseError>(failure.error)
        }
    }

    private fun item(id: String, directory: String, parent: String, agent: String? = null) =
        """{"id":"$id","parentID":"$parent","agent":${agent?.let { "\"$it\"" } ?: "null"},"location":{"directory":"$directory"}}"""

    private fun page(items: List<String>, next: String?) =
        """{"data":[${items.joinToString(",")}],"cursor":{${if (next == null) "" else "\"next\":\"$next\""}}}"""

    private fun parameters(query: String): Map<String, String> = query.split('&').associate { part ->
        val (name, value) = part.split('=', limit = 2)
        name to URLDecoder.decode(value, StandardCharsets.UTF_8)
    }

    private fun connection(port: Int, directory: String): OpenCodeConnection = OpenCodeConnection(
        url = URI("http://127.0.0.1:$port"),
        pid = 123,
        version = "2.1.4",
        directory = directory,
        authorizationHeader = "Basic native-test",
    )
}

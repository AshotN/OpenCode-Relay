package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class SessionChangesTest {
    @Test
    fun `latest turn preserves raw patches and native counts without a range`() {
        withTestServer { server, port ->
            server.createContext("/api/session") { exchange ->
                assertEquals("GET", exchange.requestMethod)
                assertEquals("/api/session/ses%20%2F/diff", exchange.requestURI.toString())
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                val body = """{"data":[
                    {"file":"src/a.kt","patch":"@@ -1 +1 @@\n-old\n+new\n","additions":7,"deletions":4,"status":"modified"},
                    {"file":"image.png","patch":"","additions":0,"deletions":0,"status":"added"},
                    {"file":"large.txt","patch":"","additions":0,"deletions":900,"status":"deleted"}
                ]}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val result = SessionApiClient().fetchSessionChanges(connection(port), "ses /")
            assertEquals(ApiResult.Success(listOf(
                SessionFileChange("src/a.kt", "@@ -1 +1 @@\n-old\n+new\n", 7, 4, SessionFileStatus.MODIFIED),
                SessionFileChange("image.png", "", 0, 0, SessionFileStatus.ADDED),
                SessionFileChange("large.txt", "", 0, 900, SessionFileStatus.DELETED),
            )), result)
        }
    }

    @Test
    fun `whole session requests one net diff between the first and last user messages`() {
        withTestServer { server, port ->
            val requests = CopyOnWriteArrayList<String>()
            server.createContext("/api/session") { exchange ->
                assertEquals("GET", exchange.requestMethod)
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                requests.add(exchange.requestURI.toString())
                val body = when (exchange.requestURI.rawQuery) {
                    "type=user&order=asc&limit=1" -> """{"data":[{"id":"first","type":"user"}]}"""
                    "type=user&order=desc&limit=1" -> """{"data":[{"id":"last","type":"user"}]}"""
                    else -> """{"data":[{"file":"net.txt","patch":"net patch","additions":2,"deletions":1,"status":"modified"}]}"""
                }.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().fetchSessionChanges(connection(port), "ses_1", SessionChangeScope.WHOLE_SESSION)
            val change = SessionFileChange("net.txt", "net patch", 2, 1, SessionFileStatus.MODIFIED)
            assertEquals(ApiResult.Success(listOf(change)), result)
            assertEquals(listOf(
                "/api/session/ses_1/message?type=user&order=asc&limit=1",
                "/api/session/ses_1/message?type=user&order=desc&limit=1",
                "/api/session/ses_1/diff?from=first&to=last",
            ), requests)
        }
    }

    @Test
    fun `whole session distinguishes an empty history from a failed lookup`() {
        withTestServer { server, port ->
            server.createContext("/api/session/empty/message") { exchange ->
                val body = """{"data":[]}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.createContext("/api/session/missing/message") { exchange ->
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
            val client = SessionApiClient()
            fun changes(id: String) = client.fetchSessionChanges(connection(port), id, SessionChangeScope.WHOLE_SESSION)
            assertEquals(ApiResult.Success(emptyList()), changes("empty"))
            assertEquals(ApiResult.Failure(ApiError.HttpError(404, null)), changes("missing"))
        }
    }

    private fun connection(port: Int): OpenCodeConnection = OpenCodeConnection(
        URI("http://127.0.0.1:$port"), 123, "2.1.4", "/ide/project/subdirectory", "Basic test",
    )
}

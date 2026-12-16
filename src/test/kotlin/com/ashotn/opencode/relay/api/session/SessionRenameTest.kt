package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.OpenCodeHttpTransport
import com.ashotn.opencode.relay.api.withTestServer
import com.google.gson.JsonParser
import org.junit.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class SessionRenameTest {
    @Test
    fun `rename preserves the title and allows extra time for automatic naming`() {
        withTestServer { server, port ->
            val titles = CopyOnWriteArrayList<String>()
            server.createContext("/api/session/ses_rename") { exchange ->
                assertEquals("PATCH", exchange.requestMethod)
                assertEquals("/api/session/ses_rename", exchange.requestURI.toString())
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                val payload = JsonParser.parseReader(exchange.requestBody.reader()).asJsonObject
                assertEquals(setOf("title"), payload.keySet())
                val title = payload.get("title").asString
                titles.add(title)
                if (title.isEmpty()) Thread.sleep(500)
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            val connection = OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", "/private/project", "Basic test")
            val client = SessionApiClient(OpenCodeHttpTransport(defaultReadTimeoutMs = 300))
            val title = "  Rename \"Café\"  "
            assertEquals(ApiResult.Success(Unit), client.renameSession(connection, "ses_rename", title))
            assertEquals(ApiResult.Success(Unit), client.renameSession(connection, "ses_rename", ""))
            assertEquals(listOf(title, ""), titles)
        }
    }
}

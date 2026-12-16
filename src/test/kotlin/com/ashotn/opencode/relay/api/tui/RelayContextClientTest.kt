package com.ashotn.opencode.relay.api.tui

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.google.gson.JsonParser
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RelayContextClientTest {
    @Test
    fun `registers and clears authenticated directory-scoped guidance through native RPC`() {
        withTestServer { server, port ->
            val response = AtomicReference(200 to """{"output":null}""")
            val received = AtomicReference<String>()
            val connection = OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", "/work/project +#?&/Café", "Basic test")
            server.createContext("/api/rpc/opencode-relay/setGuidance") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals("location[directory]=${connection.directory}", URLDecoder.decode(exchange.requestURI.rawQuery, Charsets.UTF_8))
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                received.set(exchange.requestBody.bufferedReader().use { it.readText() })
                val (status, text) = response.get()
                val body = text.toByteArray()
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val client = RelayContextClient()
            for (guidance in listOf("IntelliJ \"IDEA\"\nLinks: ./App.kt:42", null)) {
                assertEquals(ApiResult.Success(Unit), client.setGuidance(connection, guidance))
                val input = JsonParser.parseString(received.get()).asJsonObject.get("input")
                if (guidance == null) assertTrue(input.isJsonNull) else assertEquals(guidance, input.asString)
            }

            response.set(400 to """{"_tag":"RpcError","type":"rpc.unavailable","message":"not registered"}""")
            assertEquals(ApiResult.Success(Unit), client.setGuidance(connection, null))
            assertIs<ApiResult.Failure>(client.setGuidance(connection, "guidance"))
            response.set(400 to """{"type":"another.error"}""")
            assertIs<ApiError.HttpError>(assertIs<ApiResult.Failure>(client.setGuidance(connection, null)).error)
            response.set(401 to "unauthorized")
            assertEquals(ApiResult.Failure(ApiError.HttpError(401, "unauthorized")), client.setGuidance(connection, null))
        }
    }
}

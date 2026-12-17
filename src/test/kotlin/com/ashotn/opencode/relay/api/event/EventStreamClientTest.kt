package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertIs

class EventStreamClientTest {

    @Test
    fun `V2 stream reports HTTP failures and refuses non SSE responses`() {
        withTestServer { server, port ->
            server.createContext("/unauthorized") { exchange ->
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
            }
            server.createContext("/json") { exchange ->
                val body = "{}".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val client = EventStreamClient()
            runBlocking {
                withTimeout(5_000) {
                    val http = client.events(URI("http://127.0.0.1:$port/unauthorized"), null).single()
                    val failure = assertIs<ApiResult.Failure>(http)
                    assertEquals(401, assertIs<ApiError.HttpError>(failure.error).statusCode)
                    val json = client.events(URI("http://127.0.0.1:$port/json"), null).single()
                    assertIs<ApiError.NetworkError>(assertIs<ApiResult.Failure>(json).error)
                }
            }
        }
    }
}

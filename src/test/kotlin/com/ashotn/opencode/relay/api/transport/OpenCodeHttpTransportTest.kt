package com.ashotn.opencode.relay.api.transport

import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Test
import java.net.URI
import kotlin.test.assertIs

class OpenCodeHttpTransportTest {
    @Test
    fun `maps request timeout to network error`() {
        withTestServer { server, port ->
            server.createContext("/slow") { exchange ->
                Thread.sleep(300)
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }

            val transport = OpenCodeHttpTransport(defaultReadTimeoutMs = 75)
            val result = transport.get(
                uri = URI("http://127.0.0.1:$port/slow"),
                authorizationHeader = null,
            )

            val failure = assertIs<ApiResult.Failure>(result)
            assertIs<ApiError.NetworkError>(failure.error)
        }
    }
}

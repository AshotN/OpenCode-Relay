package com.ashotn.opencode.relay.api.transport

import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Test
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OpenCodeHttpTransportTest {

    @Test
    fun `get returns success for 2xx response`() {
        withTestServer { server, port ->
            server.createContext("/ok") { exchange ->
                val body = "{\"status\":\"ok\"}"
                exchange.sendResponseHeaders(200, body.toByteArray(Charsets.UTF_8).size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }

            val transport = OpenCodeHttpTransport()
            val result = transport.get(URI("http://127.0.0.1:$port/ok"), authorizationHeader = null)

            val success = assertIs<ApiResult.Success<String?>>(result)
            assertEquals("{\"status\":\"ok\"}", success.value)
        }
    }

    @Test
    fun `maps non-2xx to http error with body`() {
        withTestServer { server, port ->
            server.createContext("/boom") { exchange ->
                val body = "{\"error\":\"bad request\"}"
                exchange.sendResponseHeaders(400, body.toByteArray(Charsets.UTF_8).size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }

            val transport = OpenCodeHttpTransport()
            val result = transport.get(URI("http://127.0.0.1:$port/boom"), authorizationHeader = null)

            val failure = assertIs<ApiResult.Failure>(result)
            val error = assertIs<ApiError.HttpError>(failure.error)
            assertEquals(400, error.statusCode)
            assertEquals("{\"error\":\"bad request\"}", error.body)
        }
    }

    @Test
    fun `V1 stubs fail without requests or credential lookups`() {
        withTestServer { server, port ->
            val requests = AtomicInteger()
            server.createContext("/") { exchange ->
                requests.incrementAndGet()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }

            val transport = OpenCodeHttpTransport(authorizationHeaderProvider = { error("V1 credentials requested") })
            for (result in listOf(
                transport.get(port, "/"),
                transport.post(port, "/", "{}"),
                transport.patch(port, "/", "{}"),
                transport.delete(port, "/"),
            )) {
                val failure = assertIs<ApiResult.Failure>(result)
                assertEquals("V1 API transport is disconnected", assertIs<ApiError.NetworkError>(failure.error).message)
            }
            assertEquals(0, requests.get())
        }
    }

    @Test
    fun `adds authorization header when configured`() {
        withTestServer { server, port ->
            var capturedAuthorization = ""
            server.createContext("/auth") { exchange ->
                capturedAuthorization = exchange.requestHeaders.getFirst("Authorization") ?: ""

                val response = "{}"
                exchange.sendResponseHeaders(200, response.toByteArray(Charsets.UTF_8).size.toLong())
                exchange.responseBody.use { it.write(response.toByteArray(Charsets.UTF_8)) }
            }

            val transport = OpenCodeHttpTransport(authorizationHeaderProvider = { error("V1 credentials requested") })
            val result = transport.get(URI("http://127.0.0.1:$port/auth"), authorizationHeader = "Basic abc123")

            assertIs<ApiResult.Success<String?>>(result)
            assertEquals("Basic abc123", capturedAuthorization)
        }
    }

    @Test
    fun `maps malformed json parsing to parse error`() {
        val transport = OpenCodeHttpTransport()

        val result = transport.parseJsonObject("this is not json")

        val failure = assertIs<ApiResult.Failure>(result)
        assertIs<ApiError.ParseError>(failure.error)
    }

    @Test
    fun `parseJsonElement parses valid json array`() {
        val transport = OpenCodeHttpTransport()

        val result = transport.parseJsonElement("[1,2,3]")

        val success = assertIs<ApiResult.Success<com.google.gson.JsonElement>>(result)
        assertTrue(success.value.isJsonArray)
    }

    @Test
    fun `maps timeout override to network error`() {
        withTestServer { server, port ->
            server.createContext("/slow") { exchange ->
                Thread.sleep(300)
                val body = "{}"
                exchange.sendResponseHeaders(200, body.toByteArray(Charsets.UTF_8).size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }

            val transport = OpenCodeHttpTransport(defaultConnectTimeoutMs = 3_000, defaultReadTimeoutMs = 3_000)
            val result = transport.get(
                uri = URI("http://127.0.0.1:$port/slow"),
                authorizationHeader = null,
                timeouts = OpenCodeHttpTransport.Timeouts(readTimeoutMs = 75),
            )

            val failure = assertIs<ApiResult.Failure>(result)
            assertIs<ApiError.NetworkError>(failure.error)
        }
    }

    @Test
    fun `maps connection refused to network error`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val transport = OpenCodeHttpTransport(defaultConnectTimeoutMs = 50, defaultReadTimeoutMs = 50)

        val result = transport.get(URI("http://127.0.0.1:$closedPort/api/info"), authorizationHeader = null)

        val failure = assertIs<ApiResult.Failure>(result)
        val error = assertIs<ApiError.NetworkError>(failure.error)
        assertTrue(error.message.isNotBlank())
    }

    @Test
    fun `mapJsonObjectResponse maps object payload`() {
        val transport = OpenCodeHttpTransport()

        val result = transport.mapJsonObjectResponse(ApiResult.Success("{\"id\":\"ses_1\"}")) { obj ->
            ApiResult.Success(obj.get("id").asString)
        }

        val success = assertIs<ApiResult.Success<String>>(result)
        assertEquals("ses_1", success.value)
    }

    @Test
    fun `mapJsonArrayResponse propagates parse failure without invoking transform`() {
        val transport = OpenCodeHttpTransport()
        var transformInvoked = false

        val result = transport.mapJsonArrayResponse(ApiResult.Success("{\"id\":\"ses_1\"}")) {
            transformInvoked = true
            ApiResult.Success(it.size())
        }

        assertIs<ApiResult.Failure>(result)
        assertEquals(false, transformInvoked)
    }

    @Test
    fun `withParseContext prefixes parse error message`() {
        val endpoint = ApiEndpoint(HttpMethod.GET, "/session")
        val result = ApiResult.Failure(ApiError.ParseError("Expected JSON array"))
            .withParseContext(endpoint)

        val failure = assertIs<ApiResult.Failure>(result)
        val error = assertIs<ApiError.ParseError>(failure.error)
        assertEquals("GET /session: Expected JSON array", error.message)
    }

    @Test
    fun `withParseContext leaves non-parse failures unchanged`() {
        val original = ApiResult.Failure(ApiError.HttpError(500, "boom"))

        val result = original.withParseContext(ApiEndpoint(HttpMethod.GET, "/session"))

        assertEquals(original, result)
    }
}

package com.ashotn.opencode.relay.api.service

import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ManagedServiceClientTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `browser pairing authenticates and only puts a valid pairing code in the URL`() {
        withTestServer { server, port ->
            val response = AtomicReference("""{"code":"native_pairing-code"}""")
            server.createContext("/api/pair") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals("/api/pair", exchange.requestURI.toString())
                assertEquals("Basic secret", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("{}", exchange.requestBody.bufferedReader().use { it.readText() })
                val body = response.get().toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val connection =
                OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", "/work/project", "Basic secret")
            val client = ManagedServiceClient()
            val url = assertIs<ApiResult.Success<URI>>(client.pairBrowser(connection)).value
            assertEquals("http://127.0.0.1:$port/auth/connect/native_pairing-code", url.toString())

            response.set("""{"code":"../other?password=secret"}""")
            val failure = assertIs<ApiResult.Failure>(client.pairBrowser(connection))
            assertIs<ApiError.ParseError>(failure.error)
        }
    }

    @Test
    fun `connects to a wildcard bind address on loopback without exposing credentials`() {
        withTestServer { server, port ->
            server.createContext("/api/info") { exchange ->
                val expected = Base64.getEncoder().encodeToString("opencode:native-password".toByteArray())
                assertEquals("Basic $expected", exchange.requestHeaders.getFirst("Authorization"))
                val body = """{"version":"2.2.0","pid":123}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val file = temporaryFolder.newFile("service.json").toPath()
            Files.writeString(file, """{"url":"http://0.0.0.0:$port","pid":123,"version":"2.2.0","password":"native-password"}""")
            val directory = temporaryFolder.newFolder("project with spaces").absolutePath
            val result = ManagedServiceClient().discover(file, directory)
            val connection = assertNotNull(assertIs<ApiResult.Success<OpenCodeConnection?>>(result).value)
            assertEquals("http://127.0.0.1:$port", connection.url.toString())
            assertEquals(directory, connection.directory)
            assertFalse(result.toString().contains("native-password"))
            assertFalse(result.toString().contains("Basic "))
        }
    }

    @Test
    fun `rejects failed authentication and mismatched service identity`() {
        withTestServer { server, port ->
            val response = AtomicReference(401 to "unauthorized")
            server.createContext("/api/info") { exchange ->
                val (status, body) = response.get()
                exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            val file = temporaryFolder.newFile("service.json").toPath()
            Files.writeString(file, """{"url":"http://127.0.0.1:$port","pid":123,"version":"2.1.4"}""")
            val client = ManagedServiceClient()
            val directory = temporaryFolder.root.absolutePath
            assertEquals(ApiResult.Failure(ApiError.HttpError(401, "unauthorized")), client.discover(file, directory))

            for (body in listOf(
                """{"version":"2.1.4","pid":456}""",
                """{"version":"2.2.0","pid":123}""",
            )) {
                response.set(200 to body)
                val failure = assertIs<ApiResult.Failure>(client.discover(file, directory))
                assertIs<ApiError.ParseError>(failure.error)
            }
        }
    }

    @Test
    fun `missing registration is normal and corrupt registration does not leak the password`() {
        val file = temporaryFolder.root.toPath().resolve("service.json")
        val directory = temporaryFolder.root.absolutePath
        val client = ManagedServiceClient()
        assertEquals(ApiResult.Success(null), client.discover(file, directory))
        assertFalse(Files.exists(file))

        for (invalid in listOf(
            """{"password":"secret-marker", broken}""",
            """{"url":"http://user:secret-marker@127.0.0.1:0","pid":123}""",
        )) {
            Files.writeString(file, invalid)
            val failure = assertIs<ApiResult.Failure>(client.discover(file, directory))
            assertNull(assertIs<ApiError.ParseError>(failure.error).cause)
            assertFalse(failure.toString().contains("secret-marker"))
        }
    }
}

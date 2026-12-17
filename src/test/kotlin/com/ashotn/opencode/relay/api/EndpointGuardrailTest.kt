package com.ashotn.opencode.relay.api

import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.name
import kotlin.test.assertTrue

class EndpointGuardrailTest {

    @Test
    fun `forbids domain endpoint factories under transport package`() {
        val transportRoot = Paths.get("src/main/kotlin/com/ashotn/opencode/relay/api/transport")
        val violations = Files.walk(transportRoot).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.name.endsWith("Endpoints.kt") }.toList()
        }
        assertTrue(violations.isEmpty(), "Endpoint definitions must live outside api.transport: $violations")
    }
}

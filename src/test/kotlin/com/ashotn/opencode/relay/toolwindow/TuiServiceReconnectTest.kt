package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class TuiServiceReconnectTest : BasePlatformTestCase() {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun testServiceReplacementRestoresGuidanceAndRechecksGitWhileTheOldStreamIsSilent() {
        val gitDirectory = Path.of(requireNotNull(project.basePath), ".git")
        if (Files.notExists(gitDirectory)) {
            Files.createDirectories(gitDirectory)
            Disposer.register(testRootDisposable) { FileUtil.delete(gitDirectory.toFile()) }
        }
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        val originalEnabled = settings.relayCompanionEnabled
        val originalPromptEnabled = settings.relayPromptEnabled
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var gitBanner: GitAvailabilityBanner? = null
        var sessions: SessionsPanel? = null
        var sync: TuiSessionSync? = null
        ReplacementService().use { native ->
            try {
                settings.serverEnvironmentVariables = listOf(
                    OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", native.root.resolve("state").toString()),
                )
                settings.relayCompanionEnabled = true
                settings.relayPromptEnabled = true
                val events = OpenCodeEventService(project, owner).events
                onEdt {
                    gitBanner = GitAvailabilityBanner()
                    sessions = SessionsPanel(project, events)
                    sync = TuiSessionSync(project, sessions, events, gitBanner)
                }
                val executable = native.root.resolve("opencode").toFile().apply {
                    writeText("#!/bin/sh\nprintf '%s\\n' \"${'$'}RELAY_TEST_CONFIG\"\n")
                    setExecutable(true)
                }
                val preparation = CoroutineScope(Dispatchers.EDT).async {
                    sync!!.prepare(executable.path, mapOf("RELAY_TEST_CONFIG" to native.root.resolve("config").toString()))
                }
                val environment = try {
                    awaitCondition("Companion preparation did not finish") { preparation.isCompleted }
                    preparation.getCompleted()
                } finally {
                    preparation.cancel()
                }
                val expected = JsonParser.parseString(environment.getValue("RELAY_IDE_CONTEXT")).asJsonObject.get("guidance")
                assertFalse(expected.isJsonNull)
                awaitCondition("Initial guidance was not registered") { native.registrations[1].isDone }
                assertEquals(expected, native.registrations[1].get())
                awaitCondition("Missing Git did not show a persistent banner") { gitBanner!!.isVisible }
                onEdt {
                    sync!!.stop()
                    assertTrue("Stopping the TUI must not dismiss the server warning", gitBanner!!.isVisible)
                }

                // The endpoint stays the same, and the old response is never ended by the fixture.
                native.replace()
                awaitCondition("Replacement guidance was not registered while the old SSE response remained open") {
                    native.registrations[2].isDone
                }
                assertEquals(expected, native.registrations[2].get())
                awaitCondition("Banner did not clear after Git became available") { !gitBanner!!.isVisible }
            } finally {
                onEdt {
                    sync?.let { Disposer.dispose(it) }
                    sessions?.let { Disposer.dispose(it) }
                }
                runBlocking { owner.coroutineContext.job.cancelAndJoin() }
                settings.serverEnvironmentVariables = originalEnvironment
                settings.relayCompanionEnabled = originalEnabled
                settings.relayPromptEnabled = originalPromptEnabled
            }
        }
    }

    private class ReplacementService : AutoCloseable {
        val root: Path = Files.createTempDirectory("relay-service-replacement")
        private val release = CountDownLatch(1)
        val registrations = List(3) { CompletableFuture<JsonElement>() }
        private val current = AtomicInteger(1)
        private val executor = Executors.newCachedThreadPool { Thread(it, "relay-replacement-fixture").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val registration = root.resolve("state/opencode/service.json")

        init {
            server.executor = executor
            server.createContext("/api/info") { exchange ->
                val generation = current.get()
                if (authorize(exchange, generation)) respond(exchange, """{"pid":$generation,"version":"${version(generation)}"}""")
            }
            server.createContext("/api/event") { exchange ->
                val generation = current.get()
                if (authorize(exchange, generation)) {
                    exchange.responseHeaders.add("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { output ->
                        output.write("data: {\"type\":\"server.connected\",\"data\":{}}\n\n".toByteArray())
                        output.flush()
                        release.await()
                    }
                }
            }
            server.createContext("/api/rpc/opencode-relay/setGuidance") { exchange ->
                val generation = current.get()
                if (authorize(exchange, generation)) {
                    val input = JsonParser.parseString(exchange.requestBody.bufferedReader().use { it.readText() }).asJsonObject.get("input")
                    respond(exchange, """{"output":null}""")
                    registrations[generation].complete(input)
                }
            }
            server.createContext("/api/rpc/opencode-relay/checkGit") { exchange ->
                val generation = current.get()
                if (authorize(exchange, generation)) {
                    respond(exchange, """{"output":${generation == 2}}""")
                }
            }
            Files.createDirectories(registration.parent)
            writeRegistration()
            server.start()
        }

        fun replace() {
            current.set(2)
            writeRegistration()
        }

        private fun writeRegistration() {
            val generation = current.get()
            val temporary = root.resolve("replacement.json")
            Files.writeString(temporary, """{"url":"http://127.0.0.1:${server.address.port}","pid":$generation,"version":"${version(generation)}","password":"fixture-$generation"}""")
            Files.move(temporary, registration, ATOMIC_MOVE, REPLACE_EXISTING)
        }

        private fun version(generation: Int) = if (generation == 1) "2.1.4" else "2.2.6"

        private fun authorize(exchange: HttpExchange, generation: Int): Boolean {
            val expected = "Basic " + Base64.getEncoder().encodeToString("opencode:fixture-$generation".toByteArray())
            if (exchange.requestHeaders.getFirst("Authorization") == expected) return true
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
            return false
        }

        private fun respond(exchange: HttpExchange, body: String) {
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        override fun close() {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
            FileUtil.delete(root.toFile())
        }
    }
}

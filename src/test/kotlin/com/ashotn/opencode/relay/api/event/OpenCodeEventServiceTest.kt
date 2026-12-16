package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.settings.snapshot
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OpenCodeEventServiceTest : BasePlatformTestCase() {
    fun testConsumersShareOneStreamAndEnvironmentChangesRestartItForEveryone() {
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val homes = Files.createTempDirectory("relay-native-events")
        try {
            withTestServer { oldServer, oldPort ->
                withTestServer { newServer, newPort ->
                    val old = FakeService(oldServer, oldPort, Files.createDirectory(homes.resolve("old")))
                    val new = FakeService(newServer, newPort, Files.createDirectory(homes.resolve("new")))
                    try {
                        settings.serverEnvironmentVariables = old.environment
                        val service = OpenCodeEventService(project, owner)

                        runBlocking {
                            val first = async(start = CoroutineStart.UNDISPATCHED) { service.events.first() }
                            val events = Channel<OpenCodeEvent>(Channel.UNLIMITED)
                            val second = launch(start = CoroutineStart.UNDISPATCHED) {
                                service.events.collect { events.send(it) }
                            }
                            withTimeout(10_000) {
                                old.send("server.connected")
                                assertEquals("server.connected", first.await().type)
                                assertEquals("server.connected", events.receive().type)

                                old.send("rpc.example.custom")
                                assertEquals("rpc.example.custom", events.receive().type)
                                assertEquals(1, old.streamRequests.get())

                                ApplicationManager.getApplication().invokeAndWait {
                                    val previous = settings.snapshot()
                                    settings.serverEnvironmentVariables = new.environment
                                    project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                                        .onSettingsChanged(previous, settings.snapshot())
                                }
                                new.send("server.connected")
                                assertEquals("server.connected", events.receive().type)
                                assertTrue(old.closed.await(5, TimeUnit.SECONDS))
                                assertEquals(1, new.streamRequests.get())

                                second.cancelAndJoin()
                                assertTrue(new.closed.await(5, TimeUnit.SECONDS))
                            }
                        }
                    } finally {
                        old.running.set(false)
                        new.running.set(false)
                    }
                }
            }
        } finally {
            runBlocking { owner.coroutineContext.job.cancelAndJoin() }
            settings.serverEnvironmentVariables = originalEnvironment
            FileUtil.delete(homes.toFile())
        }
    }

    private class FakeService(server: HttpServer, port: Int, home: Path) {
        val environment = listOf(OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", home.toString()))
        val streamRequests = AtomicInteger()
        val closed = CountDownLatch(1)
        val running = AtomicBoolean(true)
        private val frames = LinkedBlockingQueue<String>()

        init {
            Files.createDirectory(home.resolve("opencode"))
            Files.writeString(
                home.resolve("opencode/service.json"),
                """{"url":"http://127.0.0.1:$port","pid":$port,"version":"2.1.4"}"""
            )
            server.createContext("/api/info") { exchange ->
                val body = """{"pid":$port,"version":"2.1.4"}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.createContext("/api/event") { exchange ->
                streamRequests.incrementAndGet()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                try {
                    exchange.responseBody.use { output ->
                        while (running.get()) {
                            val frame = frames.poll(50, TimeUnit.MILLISECONDS) ?: ": heartbeat\n\n"
                            output.write(frame.toByteArray())
                            output.flush()
                        }
                    }
                } catch (_: IOException) {
                    // The client closes the socket when its last subscriber leaves or ENV changes.
                } finally {
                    closed.countDown()
                }
            }
        }

        fun send(type: String) {
            frames.add("data: {\"type\":\"$type\",\"data\":{}}\n\n")
        }
    }
}

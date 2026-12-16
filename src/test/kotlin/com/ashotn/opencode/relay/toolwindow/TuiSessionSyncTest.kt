package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.tui.TuiSessionPlugin
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton

class TuiSessionSyncTest : BasePlatformTestCase() {
    fun testGitInitializationCheckAgainRequiresConfirmationAndKeepsWarningUntilReloadSucceeds() {
        withTestServer { server, port ->
            val reloads = AtomicInteger()
            val reloadStatus = AtomicInteger(500)
            val diagnostic = AtomicReference("null")
            val directory = requireNotNull(project.basePath)
            server.createContext("/api/rpc/opencode-relay/checkGit") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("location[directory]=$directory", URLDecoder.decode(exchange.requestURI.rawQuery, Charsets.UTF_8))
                val body = """{"output":${diagnostic.get()}}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.createContext("/api/location/reload") { exchange ->
                assertEquals("POST", exchange.requestMethod)
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                assertEquals("/api/location/reload", exchange.requestURI.toString())
                reloads.incrementAndGet()
                exchange.sendResponseHeaders(reloadStatus.get(), -1)
                exchange.close()
            }
            val gitDirectory = Path.of(directory, ".git")
            assertFalse(Files.exists(gitDirectory))
            lateinit var banner: GitAvailabilityBanner
            lateinit var sync: TuiSessionSync
            onEdt {
                val events = MutableSharedFlow<OpenCodeEvent>()
                banner = GitAvailabilityBanner()
                val sessions = SessionsPanel(project, events)
                Disposer.register(testRootDisposable, sessions)
                sync = TuiSessionSync(project, sessions, events, banner) {
                    ApiResult.Success(OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.2.7", directory, "Basic test"))
                }
                Disposer.register(testRootDisposable, sync)
                sync.confirmGitRefresh = { false }
            }
            fun clickCheckAgain() {
                fun button() = UIUtil.findComponentsOfType(banner, JButton::class.java).single { it.text == "Check again" }
                onEdt {
                    button().doClick()
                    assertFalse(button().isEnabled)
                }
                awaitCondition { button().isEnabled }
            }
            clickCheckAgain()
            onEdt { assertFalse("A failed diagnostic must not claim Git is missing", banner.isVisible) }
            diagnostic.set("true")
            clickCheckAgain()
            onEdt {
                assertTrue(banner.isVisible)
                assertTrue(UIUtil.findComponentsOfType(banner, JBLabel::class.java).single().text.contains("Git isn't initialized"))
            }
            Files.createDirectories(gitDirectory)
            Disposer.register(testRootDisposable) { com.intellij.openapi.util.io.FileUtil.delete(gitDirectory.toFile()) }
            clickCheckAgain()
            assertEquals("Cancelling confirmation must not reload other projects", 0, reloads.get())
            onEdt {
                assertTrue(banner.isVisible)
                sync.confirmGitRefresh = { true }
            }
            clickCheckAgain()
            assertEquals(1, reloads.get())
            onEdt { assertTrue("A failed reload must leave Check again available", banner.isVisible) }
            reloadStatus.set(204)
            clickCheckAgain()
            assertEquals(2, reloads.get())
            onEdt { assertFalse(banner.isVisible) }
        }
    }

    fun testFailedPreparationLeavesTheSharedCompanionAndServiceAlone() {
        val root = Files.createTempDirectory("relay-failed-preparation").toFile()
        val config = root.resolve("config").toPath()
        val events = MutableSharedFlow<OpenCodeEvent>()
        val reads = AtomicInteger()
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnabled = settings.relayCompanionEnabled
        try {
            TuiSessionPlugin.install(config)
            val installed = config.resolve("plugins/opencode-relay-session-sync")
            Files.delete(installed.resolve("tui.js"))
            Files.createDirectory(installed.resolve("tui.js"))
            lateinit var sync: TuiSessionSync
            onEdt {
                settings.relayCompanionEnabled = true
                val sessions = SessionsPanel(project, events)
                Disposer.register(testRootDisposable, sessions)
                sync = TuiSessionSync(project, sessions, events) {
                    reads.incrementAndGet()
                    ApiResult.Success(null)
                }
                Disposer.register(testRootDisposable, sync)
            }
            assertTrue(sync.prepareOnEdt(root).isEmpty())
            awaitCondition { events.subscriptionCount.value == 0 }
            assertEquals("Preparation failure must not clear another IDE's guidance", 0, reads.get())
            assertTrue(Files.exists(installed.resolve("server.js")))
        } finally {
            settings.relayCompanionEnabled = originalEnabled
            root.deleteRecursively()
        }
    }

    fun testCompanionAndPromptSettingsControlRegistrationOnPluginReload() = withTestServer { server, port ->
        val received = LinkedBlockingQueue<JsonElement>()
        server.createContext("/api/rpc/opencode-relay/setGuidance") { exchange ->
            received.add(JsonParser.parseReader(exchange.requestBody.reader()).asJsonObject.get("input"))
            val body = """{"output":null}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        fun nextRegistration(): JsonElement {
            awaitCondition { received.isNotEmpty() }
            return received.remove()
        }

        val root = Files.createTempDirectory("relay-context").toFile()
        val directory = requireNotNull(project.basePath)
        val connection = OpenCodeConnection(URI("http://127.0.0.1:$port"), port.toLong(), "2.1.4", directory, null)
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 8)
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnabled = settings.relayCompanionEnabled
        val originalPromptEnabled = settings.relayPromptEnabled
        lateinit var sync: TuiSessionSync
        try {
            onEdt {
                settings.relayCompanionEnabled = false
                settings.relayPromptEnabled = true
                val sessions = SessionsPanel(project, events)
                Disposer.register(testRootDisposable, sessions)
                sync = TuiSessionSync(project, sessions, events) { ApiResult.Success(connection) }
                Disposer.register(testRootDisposable, sync)
            }
            assertTrue(sync.prepareOnEdt(root).isEmpty())
            assertTrue(nextRegistration().isJsonNull)
            assertFalse(root.resolve("config").exists())

            onEdt { settings.relayCompanionEnabled = true }
            val environment = sync.prepareOnEdt(root)
            assertEquals(setOf("RELAY_TUI_BRIDGE_PORT", "RELAY_TUI_BRIDGE_TOKEN", "RELAY_IDE_CONTEXT"), environment.keys)
            assertFalse(Files.exists(Path.of(directory, ".opencode")))
            val context = JsonParser.parseString(environment.getValue("RELAY_IDE_CONTEXT")).asJsonObject
            assertEquals(directory, context.get("directory").asString)
            val guidance = context.get("guidance")
            assertTrue(guidance.asString.contains("./path/to/File.kt:42"))
            assertTrue(guidance.asString.contains("OpenCode Relay (plugin version"))
            onEdt { sync.stop() }
            events.tryEmit(OpenCodeEvent("plugin.updated", JsonObject(), "/another/project"))
            events.tryEmit(OpenCodeEvent("plugin.updated", JsonObject(), directory))
            assertEquals(guidance, nextRegistration())

            onEdt { settings.relayCompanionEnabled = false }
            assertTrue(sync.prepareOnEdt(root).isEmpty())
            assertTrue(nextRegistration().isJsonNull)
            assertTrue(root.resolve("config/plugins/opencode-relay-session-sync/server.js").isFile)
            awaitCondition { events.subscriptionCount.value == 0 }

            onEdt {
                settings.relayCompanionEnabled = true
                settings.relayPromptEnabled = false
            }
            val noPrompt = sync.prepareOnEdt(root)
            assertEquals(environment.keys, noPrompt.keys)
            assertTrue(JsonParser.parseString(noPrompt.getValue("RELAY_IDE_CONTEXT")).asJsonObject.get("guidance").isJsonNull)
            events.tryEmit(OpenCodeEvent("plugin.updated", JsonObject(), directory))
            assertTrue(nextRegistration().isJsonNull)

            onEdt { Disposer.dispose(sync) }
            awaitCondition { events.subscriptionCount.value == 0 }
            assertTrue("Disposal must not clear shared guidance", received.isEmpty())
        } finally {
            settings.relayCompanionEnabled = originalEnabled
            settings.relayPromptEnabled = originalPromptEnabled
            root.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TuiSessionSync.prepareOnEdt(root: File): Map<String, String> {
        val executable = root.resolve("opencode").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"${'$'}RELAY_TEST_CONFIG\"\n")
            setExecutable(true)
        }
        val preparation = CoroutineScope(Dispatchers.EDT).async {
            prepare(executable.path, mapOf("RELAY_TEST_CONFIG" to root.resolve("config").path))
        }
        try {
            awaitCondition { preparation.isCompleted }
            return preparation.getCompleted()
        } finally {
            preparation.cancel()
        }
    }
}

package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.OpenCodeExecutableResolutionState
import com.ashotn.opencode.relay.OpenCodeInfo
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.util.applyStrings
import com.intellij.ide.HelpTooltip
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LaunchActionsTest : BasePlatformTestCase() {
    fun testLaunchTooltipsShowTheDescriptionWhenEnabledAndDisabled() {
        ApplicationManager.getApplication().invokeAndWait {
            for ((action, strings) in listOf(
                OpenTerminalAction(project) to ActionStrings.OPEN_TERMINAL,
                OpenBrowserAction(project) to ActionStrings.OPEN_BROWSER,
            )) {
                val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
                val button = object : ActionButton(action, event.presentation, "test", Dimension(22, 22)) {
                    fun refreshTooltip() = updateToolTipText()
                }
                try {
                    for (enabled in listOf(true, false)) {
                        event.applyStrings(strings, enabled)
                        button.refreshTooltip()
                        val tooltip = HelpTooltip.getTooltipFor(button)
                        assertEquals(strings.text, tooltip!!.title!!.get())
                        assertEquals(if (enabled) strings.description else strings.disabledDescription, tooltip.description)
                    }
                } finally {
                    HelpTooltip.dispose(button)
                }
            }
        }
    }

    fun testTerminalUsesTheProjectEnvironmentAndNativeClient() {
        if (!SystemInfo.isLinux) return
        val root = Files.createTempDirectory("relay external terminal ").toFile()
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        val executable = root.resolve("opencode cli")
        val terminal = root.resolve("x-terminal-emulator").apply {
            createNewFile()
            setExecutable(true)
        }
        val launches = LinkedBlockingQueue<ProcessBuilder>()
        val action = OpenTerminalAction(project) { builder ->
            assertFalse(ApplicationManager.getApplication().isDispatchThread)
            launches.add(builder)
        }
        try {
            settings.serverEnvironmentVariables = listOf(
                OpenCodeSettings.EnvironmentVariable("PATH", root.path),
                OpenCodeSettings.EnvironmentVariable("TEST_VALUE", "work profile with 'quotes' & spaces"),
            )
            OpenCodePlugin.getInstance(project).setExecutableResolutionState(
                OpenCodeExecutableResolutionState.Resolved(OpenCodeInfo(executable.path, "2.1.4")),
            )
            ApplicationManager.getApplication().invokeAndWait {
                val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
                action.update(event)
                assertTrue(event.presentation.isEnabled)
                action.actionPerformed(event)
            }
            val builder = launches.poll(5, TimeUnit.SECONDS) ?: error("Terminal was not launched")
            val command = builder.command()
            assertEquals(terminal.path, command.first())
            assertEquals(root.path, builder.environment()["PATH"])
            assertEquals("work profile with 'quotes' & spaces", builder.environment()["TEST_VALUE"])
            assertEquals(project.basePath, builder.directory().path)
            assertEquals(listOf(executable.path, project.basePath), command.takeLast(2))
        } finally {
            OpenCodePlugin.getInstance(project).setExecutableResolutionState(OpenCodeExecutableResolutionState.NotFound)
            settings.serverEnvironmentVariables = originalEnvironment
            root.deleteRecursively()
        }
    }

    fun testBrowserDiscoversAndPairsOnlyOnClickAndOpensOnTheEdt() {
        val root = Files.createTempDirectory("relay-browser-pairing").toFile()
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        try {
            settings.serverEnvironmentVariables =
                listOf(OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", root.path))
            val registration = root.resolve("opencode/service.json").apply { parentFile.mkdirs() }
            withTestServer { server, port ->
                registration.writeText("""{"url":"http://127.0.0.1:$port","pid":123,"password":"native-password"}""")
                val requests = AtomicInteger()
                server.createContext("/") { exchange ->
                    requests.incrementAndGet()
                    val text = when (exchange.requestURI.path) {
                        "/api/info" -> """{"version":"2.1.4","pid":123}"""
                        "/api/pair" -> """{"code":"one-time-code","expires_in":300}"""
                        else -> error("Unexpected request")
                    }
                    val body = text.toByteArray()
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                val opened = LinkedBlockingQueue<URI>()
                val action = OpenBrowserAction(project) { uri ->
                    assertTrue(ApplicationManager.getApplication().isDispatchThread)
                    opened.add(uri)
                }
                ApplicationManager.getApplication().invokeAndWait {
                    val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
                    action.update(event)
                    assertEquals(0, requests.get())
                    action.actionPerformed(event)
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (opened.isEmpty() && System.nanoTime() < deadline) {
                    ApplicationManager.getApplication().invokeAndWait(UIUtil::dispatchAllInvocationEvents)
                    Thread.sleep(10)
                }
                assertEquals(URI("http://127.0.0.1:$port/auth/connect/one-time-code"), opened.poll())
                assertEquals(2, requests.get())
            }
        } finally {
            settings.serverEnvironmentVariables = originalEnvironment
            root.deleteRecursively()
        }
    }
}

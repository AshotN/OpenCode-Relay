package com.ashotn.opencode.relay.settings

import com.ashotn.opencode.relay.OpenCodeExecutableResolutionState
import com.ashotn.opencode.relay.OpenCodeIcons
import com.ashotn.opencode.relay.OpenCodeInfo
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.actions.ToggleBraveModeAction
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit

class NativeAutoAcceptTest : BasePlatformTestCase() {
    fun testActionFollowsNativeConfigAndEnvironment() {
        val root = Files.createTempDirectory("relay-native-autoaccept").toFile()
        val settings = OpenCodeSettings.getInstance(project)
        val originalEnvironment = settings.serverEnvironmentVariables
        val first = root.resolve("first").apply { mkdir() }
        val second = root.resolve("second").apply { mkdir() }
        val file = first.resolve("cli.json")
        file.writeText("{\"session\": {\"permissions\": \"autoaccept\"}}")
        val executable = root.resolve("opencode").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' \"${'$'}RELAY_TEST_CONFIG\"\n")
            setExecutable(true)
        }
        lateinit var action: ToggleBraveModeAction
        fun environment(directory: String) = listOf(
            OpenCodeSettings.EnvironmentVariable("RELAY_TEST_CONFIG", directory),
            OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", root.resolve("state").path),
        )

        fun awaitState(selected: Boolean?) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                var matched = false
                ApplicationManager.getApplication().invokeAndWait {
                    UIUtil.dispatchAllInvocationEvents()
                    val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
                    action.update(event)
                    matched = event.presentation.isEnabled == (selected != null) &&
                            (selected == null || action.isSelected(event) == selected)
                    if (matched && selected != null) {
                        assertSame(
                            if (selected) OpenCodeIcons.LightningFilled else OpenCodeIcons.Lightning,
                            event.presentation.icon,
                        )
                    }
                }
                if (matched) return
                Thread.sleep(10)
            }
            fail("Native Auto Accept state did not settle")
        }
        try {
            ApplicationManager.getApplication().invokeAndWait {
                settings.serverEnvironmentVariables = environment(first.path)
                OpenCodePlugin.getInstance(project).setExecutableResolutionState(
                    OpenCodeExecutableResolutionState.Resolved(OpenCodeInfo(executable.path, "2.1.4")),
                )
                action = ToggleBraveModeAction(project)
            }
            awaitState(true)
            val replacement = first.resolve("cli.json.tmp").toPath()
            Files.writeString(replacement, """{"session": {"permissions": "prompt"}}""")
            Files.move(replacement, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            awaitState(false)
            for (invalid in listOf(
                "{invalid}",
                "{\"session\": null}",
                "{\"session\": {\"permissions\": null}}",
                "{\"session\": {\"permissions\": \"unknown\"}}",
            )) {
                file.writeText(invalid)
                awaitState(null)
                file.writeText("{\"session\": {\"permissions\": \"autoaccept\"}}")
                awaitState(true)
            }
            Files.delete(file.toPath())
            awaitState(null)
            file.writeText("{}")
            awaitState(false)

            ApplicationManager.getApplication().invokeAndWait {
                val old = settings.snapshot()
                settings.serverEnvironmentVariables = environment(second.path)
                project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                    .onSettingsChanged(old, settings.snapshot())
            }
            awaitState(null)
            assertFalse(second.resolve("cli.json").exists())
            second.resolve("cli.json").writeText("{}")
            awaitState(false)
            ApplicationManager.getApplication().invokeAndWait {
                val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
                action.actionPerformed(event)
                assertFalse("The toggle must wait for a saved config read", Toggleable.isSelected(event.presentation))
                assertFalse(event.presentation.isEnabled)
            }
            awaitState(true)
            assertTrue(second.resolve("cli.json").readText().contains("autoaccept"))
            assertEquals("{}", file.readText())
        } finally {
            ApplicationManager.getApplication().invokeAndWait {
                OpenCodePlugin.getInstance(project)
                    .setExecutableResolutionState(OpenCodeExecutableResolutionState.NotFound)
                settings.serverEnvironmentVariables = originalEnvironment
                UIUtil.dispatchAllInvocationEvents()
            }
            root.deleteRecursively()
        }
    }
}

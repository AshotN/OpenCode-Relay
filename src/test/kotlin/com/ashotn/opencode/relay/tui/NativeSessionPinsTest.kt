package com.ashotn.opencode.relay.tui

import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.settings.snapshot
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files

class NativeSessionPinsTest : BasePlatformTestCase() {
    fun testEnvironmentChangesSwitchTheNativeStateFileAndDiscardPreviousPins() {
        val settings = OpenCodeSettings.getInstance(project)
        val original = settings.serverEnvironmentVariables
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = Files.createTempDirectory("relay-pins")
        fun environment(name: String) =
            listOf(OpenCodeSettings.EnvironmentVariable("XDG_STATE_HOME", root.resolve(name).toString()))
        try {
            val oldFile = Files.createDirectories(root.resolve("old/opencode")).resolve("session.json")
            Files.writeString(oldFile, """{"pinned":["old"]}""")
            settings.serverEnvironmentVariables = environment("old")
            val service = NativeSessionPins(project, owner)
            runBlocking {
                val updates = Channel<Set<String>>(Channel.UNLIMITED)
                val watch = launch { service.pins.collect { updates.send(it) } }
                suspend fun awaitPins(expected: Set<String>) = withTimeout(5000) {
                    while (updates.receive() != expected) Unit
                }
                try {
                    awaitPins(setOf("old"))
                    ApplicationManager.getApplication().invokeAndWait {
                        val previous = settings.snapshot()
                        settings.serverEnvironmentVariables = environment("new")
                        project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                            .onSettingsChanged(previous, settings.snapshot())
                    }
                    awaitPins(emptySet())
                    assertFalse(Files.exists(root.resolve("new")))
                    val newFile = Files.createDirectories(root.resolve("new/opencode")).resolve("session.json")
                    Files.writeString(newFile, """{"pinned":["new"]}""")
                    awaitPins(setOf("new"))
                    assertEquals("""{"pinned":["old"]}""", Files.readString(oldFile))
                } finally {
                    watch.cancelAndJoin()
                }
            }
        } finally {
            runBlocking { owner.coroutineContext.job.cancelAndJoin() }
            settings.serverEnvironmentVariables = original
            FileUtil.delete(root.toFile())
        }
    }
}

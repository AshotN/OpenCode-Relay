package com.ashotn.opencode.relay

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.settings.snapshot
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl
import com.intellij.openapi.fileEditor.impl.MemoryDiskConflictResolver
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.flow.MutableSharedFlow
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class OpenCodeFileSyncTest : BasePlatformTestCase() {
    private lateinit var directory: Path
    private lateinit var root: VirtualFile
    private lateinit var sync: OpenCodeFileSync
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 64)

    override fun setUp() {
        super.setUp()
        directory = Files.createTempDirectory("relay-file-sync")
        Disposer.register(testRootDisposable) { FileUtil.delete(directory.toFile()) }
    }

    fun testToolEventsRefreshDocumentsNewDirectoriesBinaryFilesAndDeletionsWithoutReview() {
        Files.writeString(directory.resolve("saved.md"), "before\n")
        Files.writeString(directory.resolve("unsaved.kt"), "before\n")
        Files.writeString(directory.resolve("deleted.txt"), "before\n")
        startSync()
        val manager = FileDocumentManager.getInstance() as FileDocumentManagerImpl
        lateinit var saved: Document
        lateinit var unsaved: Document
        lateinit var deleted: VirtualFile
        var conflicts = 0
        onEdt {
            OpenCodeSettings.getInstance(project).inlineDiffEnabled = false
            saved = checkNotNull(manager.getDocument(checkNotNull(root.findChild("saved.md"))))
            unsaved = checkNotNull(manager.getDocument(checkNotNull(root.findChild("unsaved.kt"))))
            deleted = checkNotNull(root.findChild("deleted.txt"))
            manager.setAskReloadFromDisk(testRootDisposable, object : MemoryDiskConflictResolver() {
                override fun askReloadFromDisk(file: VirtualFile, document: Document): Boolean {
                    assertSame(unsaved, document)
                    conflicts++
                    return false
                }
            })
            WriteCommandAction.runWriteCommandAction(project) { unsaved.setText("local unsaved text\n") }
            Disposer.register(testRootDisposable) { manager.reloadFromDisk(unsaved) }
        }
        Files.writeString(directory.resolve("saved.md"), "external saved change\n")
        Files.writeString(directory.resolve("unsaved.kt"), "external unsaved change\n")
        Files.delete(directory.resolve("deleted.txt"))
        Files.createDirectories(directory.resolve("new/nested"))
        Files.write(directory.resolve("new/nested/added.bin"), byteArrayOf(0, 1, 2, -1))
        onEdt { assertTrue(events.tryEmit(event("session.tool.success"))) }
        awaitCondition {
            saved.text == "external saved change\n" && !deleted.isValid &&
                    root.findFileByRelativePath("new/nested/added.bin") != null && conflicts == 1
        }
        onEdt {
            assertEquals("local unsaved text\n", unsaved.text)
            assertTrue(manager.isDocumentUnsaved(unsaved))
            assertFalse(manager.isDocumentUnsaved(saved))
        }
        assertEquals("external unsaved change\n", Files.readString(directory.resolve("unsaved.kt")))
    }

    fun testUnrelatedEventsDoNotRefreshButReconnectDoes() {
        startSync()
        Files.writeString(directory.resolve("changed.txt"), "new\n")
        onEdt {
            assertTrue(events.tryEmit(event("session.text.delta")))
            assertTrue(events.tryEmit(event("session.tool.success", "$directory-other")))
            assertTrue(events.tryEmit(event("session.tool.success", null)))
        }
        waitForPendingRefresh()
        onEdt { assertNull(root.findChild("changed.txt")) }

        onEdt { assertTrue(events.tryEmit(event("server.connected", null))) }
        awaitCondition { root.findChild("changed.txt") != null }
    }

    fun testEnvironmentChangesResubscribeAndDisposalCancelsPendingRefresh() {
        startSync()
        Files.writeString(directory.resolve("after-env.txt"), "new\n")
        onEdt {
            val settings = OpenCodeSettings.getInstance(project)
            val old = settings.snapshot()
            Disposer.register(testRootDisposable) { settings.serverEnvironmentVariables = old.serverEnvironmentVariables }
            settings.serverEnvironmentVariables = listOf(OpenCodeSettings.EnvironmentVariable("RELAY_SYNC_TEST", "new"))
            project.messageBus.syncPublisher(OpenCodeSettingsChangedListener.TOPIC)
                .onSettingsChanged(old, settings.snapshot())
        }
        awaitCondition { root.findChild("after-env.txt") != null }

        Files.writeString(directory.resolve("after-disposal.txt"), "new\n")
        onEdt {
            assertTrue(events.tryEmit(event("session.tool.failed")))
            UIUtil.dispatchAllInvocationEvents()
            Disposer.dispose(sync)
        }
        awaitCondition { events.subscriptionCount.value == 0 }
        waitForPendingRefresh()
        onEdt { assertNull(root.findChild("after-disposal.txt")) }
    }

    private fun startSync() {
        onEdt {
            root = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory))
            root.children
        }
        Files.writeString(directory.resolve("ready.txt"), "ready\n")
        onEdt {
            sync = OpenCodeFileSync(project, events, FileUtil.toSystemIndependentName(directory.toString()))
            Disposer.register(testRootDisposable, sync)
        }
        awaitCondition { events.subscriptionCount.value == 1 && root.findChild("ready.txt") != null }
    }

    private fun event(type: String, location: String? = directory.toString()) = OpenCodeEvent(
        type,
        JsonObject().apply { addProperty("sessionID", "unselected-session") },
        location,
    )

    private fun waitForPendingRefresh() {
        Thread.sleep(350)
        onEdt { UIUtil.dispatchAllInvocationEvents() }
    }

    private fun onEdt(action: () -> Unit) = ApplicationManager.getApplication().invokeAndWait(action)

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            var done = false
            onEdt {
                UIUtil.dispatchAllInvocationEvents()
                done = condition()
            }
            if (done) return
            Thread.sleep(10)
        }
        fail("File synchronization did not reach the expected state")
    }
}

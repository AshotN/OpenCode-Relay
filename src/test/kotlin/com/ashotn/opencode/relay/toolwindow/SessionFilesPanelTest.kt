package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.ashotn.opencode.relay.api.session.SessionFileStatus
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onSubscription
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JList
import javax.swing.JLabel
import javax.swing.JPanel

class SessionFilesPanelTest : BasePlatformTestCase() {
    fun testRecordedDiffOpensSeparatelyFromTheEditableCurrentFile() {
        val root = Files.createTempDirectory("relay-compare-current")
        Disposer.register(testRootDisposable) { FileUtil.delete(root.toFile()) }
        Files.writeString(root.resolve(".git"), "gitdir: worktree")
        val path = Files.writeString(root.resolve("Example.kt"), "new\nmanual edit\n")
        installDiffOpening()
        lateinit var panel: SessionFilesPanel
        val change = SessionFileChange(
            "Example.kt", "--- a/Example.kt\n+++ b/Example.kt\n@@ -1 +1 @@\n-old\n+new\n",
            1, 1, SessionFileStatus.MODIFIED,
        )
        onEdt {
            checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            panel = SessionFilesPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.selectSession(SessionListItem("selected", "Review", root.toString()))
            panel.showChanges(listOf(change))
            fileList(panel).selectedIndex = 0
            val compare = SessionFilesPanel::class.java.getDeclaredField("compareBeforeAction").let {
                it.isAccessible = true
                it.get(panel) as AnAction
            }
            val event = TestActionEvent.createTestEvent(compare, DataContext.EMPTY_CONTEXT)
            compare.update(event)
            assertTrue(event.presentation.isEnabled)
            compare.actionPerformed(event)
        }
        awaitIdle(panel)
        onEdt {
            assertEquals("new\nmanual edit\n", afterText(panel.openDiffFiles().single()))
            openDiff(panel)
        }
        awaitIdle(panel)
        onEdt {
            assertEquals("new\n", afterText(panel.openDiffFiles().single { !it.compareWithCurrent }))
        }
    }

    fun testBackgroundTabsRefreshTheirOwnSessionAndScopeAndRecoverFromFailure() {
        withTestServer { server, port ->
            val bodies = java.util.concurrent.ConcurrentHashMap<String, String>()
            bodies["first/whole"] = response("same.kt")
            bodies["first/latest"] = response("same.kt")
            bodies["second/latest"] = response("other.kt")
            val failFirst = AtomicBoolean(false)
            server.createContext("/api/session") { exchange ->
                val messages = exchange.requestURI.path.endsWith("/message")
                val id = exchange.requestURI.path.split('/')[3]
                val key = "$id/${if (exchange.requestURI.rawQuery?.contains("from=") == true) "whole" else "latest"}"
                val body = if (messages) """{"data":[{"id":"anchor","type":"user"}]}"""
                    else bodies[key] ?: """{"data":[]}"""
                exchange.sendResponseHeaders(if (!messages && id == "first" && failFirst.get()) 500 else 200,
                    body.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 16)
            installDiffOpening()
            lateinit var panel: SessionFilesPanel
            lateinit var controller: SessionReviewController
            onEdt {
                panel = SessionFilesPanel(project)
                controller = SessionReviewController(project, panel, { ApiResult.Success(connection(port)) }, events)
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                controller.selectSession(session("first"))
            }
            awaitIdle(panel, "same.kt")
            onEdt { openDiff(panel) }
            awaitIdle(panel)
            lateinit var whole: SessionDiffFile
            lateinit var latest: SessionDiffFile
            onEdt {
                whole = panel.openDiffFiles().single()
                selector(panel).selectedIndex = 1
            }
            awaitIdle(panel, "same.kt")
            onEdt { openDiff(panel) }
            awaitIdle(panel)
            onEdt {
                latest = panel.openDiffFiles().single { it !== whole }
                controller.selectSession(session("second"))
            }
            awaitIdle(panel, "other.kt")
            val first = JsonObject().apply { addProperty("sessionID", "first") }
            val completed = OpenCodeEvent("session.execution.succeeded", first, project.basePath)
            onEdt {
                bodies["first/whole"] = response("same.kt", "@@ -1 +1 @@\n-old\n+whole\n")
                bodies["first/latest"] = response("same.kt", "@@ -1 +1 @@\n-old\n+latest\n")
                events.tryEmit(OpenCodeEvent("session.tool.success", first, project.basePath))
            }
            awaitCondition { afterText(whole) == "whole\n" && afterText(latest) == "latest\n" }
            onEdt {
                assertEquals(listOf("other.kt"), filePaths(panel))
                bodies["first/whole"] = """{"data":[]}"""
                bodies["first/latest"] = response("same.kt", "", 0, 0)
                events.tryEmit(completed)
            }
            awaitCondition { whole.request is MessageDiffRequest && latest.request is MessageDiffRequest }
            onEdt {
                assertTrue((whole.request as MessageDiffRequest).message.contains("No recorded changes"))
                assertTrue((latest.request as MessageDiffRequest).message.contains("Historical text unavailable"))
                failFirst.set(true)
                events.tryEmit(completed)
            }
            awaitCondition {
                listOf(whole, latest).all { (it.request as? MessageDiffRequest)?.message?.contains("HTTP 500") == true }
            }
            onEdt {
                failFirst.set(false)
                bodies["first/whole"] = response("same.kt")
                bodies["first/latest"] = response("same.kt")
                controller.selectSession(null)
                events.tryEmit(OpenCodeEvent("server.connected", JsonObject(), null))
            }
            awaitCondition { afterText(whole) == "new\n" && afterText(latest) == "new\n" }
            events.tryEmit(OpenCodeEvent("session.moved", JsonObject().apply {
                addProperty("sessionID", "first")
                add("location", JsonObject().apply { addProperty("directory", "/new-location") })
            }, project.basePath))
            awaitCondition { !whole.live && !latest.live }
            onEdt {
                assertTrue((whole.request as MessageDiffRequest).message.contains("/new-location"))
            }
        }
    }

    fun testDeletingAChildClearsItsFilesAndOpenDiff() {
        installDiffOpening()
        withTestServer { server, port ->
            val child = session("child").copy(parentID = "parent")
            val data = JsonObject().apply { addProperty("sessionID", child.id) }
            server.createContext("/api/session/child/diff") { exchange ->
                val body = response("file.kt").toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 16)
            lateinit var panel: SessionFilesPanel
            onEdt {
                panel = SessionFilesPanel(project)
                val controller = SessionReviewController(project, panel, { ApiResult.Success(connection(port)) }, events)
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                selector(panel).selectedIndex = 1
                controller.selectSession(child)
            }
            awaitIdle(panel, "file.kt")
            onEdt { openDiff(panel) }
            awaitCondition { panel.openDiffFiles().size == 1 }
            events.tryEmit(OpenCodeEvent("session.deleted", data, null))
            awaitCondition { events.subscriptionCount.value == 0 && filePaths(panel).isEmpty() }
            onEdt {
                assertTrue(panel.openDiffFiles().single().request is MessageDiffRequest)
                assertFalse(panel.openDiffFiles().single().live)
            }
        }
    }

    private fun openDiff(panel: SessionFilesPanel, index: Int = 0) {
        fileList(panel).selectedIndex = index
        val action = ActionUtil.getActions(fileList(panel)).single { it.templatePresentation.text == "Open Diff" }
        action.actionPerformed(TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT))
    }

    private fun installDiffOpening() {
        project.replaceService(DiffEditorTabFilesManager::class.java, object : DiffEditorTabFilesManager {
            override fun showDiffFile(diffFile: VirtualFile, focusEditor: Boolean, openInEditor: Boolean): Array<FileEditor> {
                val manager = FileEditorManager.getInstance(project)
                if (manager.isFileOpen(diffFile)) return manager.getAllEditors(diffFile)
                val provider = com.intellij.openapi.fileEditor.FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList
                    .single { it.editorTypeId == "DiffEditor" }
                diffFile.putUserData(com.intellij.openapi.fileEditor.FileEditorProvider.KEY, provider)
                return manager.openFile(diffFile, false)
            }
            override fun isDiffOpenedInWindow(file: VirtualFile) = false
        }, testRootDisposable)
    }

    private fun afterText(file: SessionDiffFile) = ((file.request as? ContentDiffRequest)?.contents?.get(1) as? DocumentContent)?.document?.text

    fun testCrossLocationRangeIsExplainedWithoutNotificationsButOtherBadRequestsRemainErrors() {
        withTestServer { server, port ->
            val result = AtomicReference(400 to """{"_tag":"InvalidRequestError","message":"Turn range spans a location change","field":"to"}""")
            server.createContext("/api/session") { exchange ->
                val (status, body) = if (exchange.requestURI.path.endsWith("/message")) {
                    200 to """{"data":[{"id":"anchor","type":"user"}]}"""
                } else result.get()
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val notifications = mutableListOf<Notification>()
            project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
                override fun notify(notification: Notification) {
                    if (notification.title == "Failed to refresh files") notifications.add(notification)
                }
            })
            lateinit var panel: SessionFilesPanel
            onEdt {
                panel = SessionFilesPanel(project)
                val controller = SessionReviewController(project, panel, { ApiResult.Success(connection(port)) }, MutableSharedFlow())
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                controller.selectSession(session("selected"))
            }
            awaitCondition { (fileList(panel) as JBList<*>).emptyText.text.contains("spans a directory move") }
            onEdt {
                assertTrue(notifications.isEmpty())
                result.set(200 to response("file.kt"))
                refresh(panel)
            }
            awaitIdle(panel, "file.kt")
            result.set(400 to """{"_tag":"InvalidRequestError","message":"Other invalid request","field":"to"}""")
            onEdt { refresh(panel) }
            awaitCondition { notifications.size == 1 }
            onEdt {
                assertTrue(notifications.single().content.contains("HTTP 400"))
                assertTrue(filePaths(panel).isEmpty())
            }
        }
    }

    fun testRefreshingDoesNotBlankTheListOrLoseTheSelectedFile() {
        onEdt {
            val panel = SessionFilesPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.selectSession(session("selected"))
            val first = SessionFileChange("first.kt", "", 1, 0, SessionFileStatus.ADDED)
            val second = first.copy(file = "second.kt")
            panel.showChanges(listOf(first, second))
            val list = fileList(panel)
            list.selectedIndex = 1
            panel.showLoading()
            assertEquals(second, list.selectedValue)
            panel.showChanges(listOf(second, first))
            assertEquals(second, list.selectedValue)
        }
    }

    fun testEditEventDuringDiffReadDiscardsObsoleteCountsAndRefetches() {
        withTestServer { server, port ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val additions = AtomicInteger(10)
            server.createContext("/api/session") { exchange ->
                val body = when {
                    exchange.requestURI.path.endsWith("/message") -> """{"data":[{"id":"anchor","type":"user"}]}"""
                    else -> {
                        val captured = additions.get()
                        if (captured == 15) {
                            started.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        response("agent.kt", additions = captured)
                    }
                }.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val edit = CompletableDeferred<OpenCodeEvent>()
            val events = MutableSharedFlow<OpenCodeEvent>().onSubscription {
                emit(edit.await())
                // Let the stale response through only after the controller has handled the edit.
                release.countDown()
            }
            val published = mutableListOf<Int>()
            lateinit var panel: SessionFilesPanel
            onEdt {
                panel = SessionFilesPanel(project)
                val controller = SessionReviewController(project, panel, { ApiResult.Success(connection(port)) }, events)
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                val model = fileList(panel).model
                model.addListDataListener(object : javax.swing.event.ListDataListener {
                    override fun intervalAdded(e: javax.swing.event.ListDataEvent) {
                        published.add(model.getElementAt(e.index0).additions)
                    }
                    override fun intervalRemoved(e: javax.swing.event.ListDataEvent) = Unit
                    override fun contentsChanged(e: javax.swing.event.ListDataEvent) = intervalAdded(e)
                })
                controller.selectSession(session("selected"))
            }
            awaitIdle(panel, "agent.kt")
            try {
                additions.set(15)
                onEdt { refresh(panel) }
                awaitCondition { started.count == 0L }
                additions.set(12)
                edit.complete(stepEvent())
                awaitCondition { 12 in published }
                onEdt {
                    assertFalse("A known-obsolete +15 response must not reach Files: $published", 15 in published)
                }
            } finally {
                release.countDown()
            }
        }
    }

    fun testFilenamesAreNotInterpretedAsHtml() {
        onEdt {
            val panel = SessionFilesPanel(project)
            Disposer.register(testRootDisposable, panel)
            val list = fileList(panel)
            val renderer = list.cellRenderer
            val added = SessionFileChange("src/<html>File.kt", "", 12, 0, SessionFileStatus.ADDED)
            val cell = renderer.getListCellRendererComponent(list, added, 0, false, false) as JPanel
            val name = UIUtil.findComponentsOfType(cell, JLabel::class.java).first()
            assertEquals("<html>File.kt", name.text)
            assertNull(name.getClientProperty(javax.swing.plaf.basic.BasicHTML.propertyKey))
        }
    }

    fun testReconstructionPreservesLineEndingOnlyChangesAndMissingFinalNewlines() {
        val header = "--- a/File.kt\n+++ b/File.kt\n"
        fun reconstruct(body: String) = SessionChangeDiff.from(
            SessionFileChange("File.kt", header + body, 1, 1, SessionFileStatus.MODIFIED)
        )
        assertEquals(
            SessionChangeDiff("old\n", "old\r\n"),
            reconstruct("@@ -1 +1 @@\n-old\n+old\r\n")
        )
        assertEquals(
            SessionChangeDiff("first\r\nold", "first\r\nnew\n"),
            reconstruct("@@ -1,2 +1,2 @@\n first\r\n-old\n\\ No newline at end of file\n+new\n")
        )
    }

    fun testSwitchingSessionsCancelsTheInFlightFilesRead() {
        withTestServer { server, port ->
            server.createContext("/api/session/second/diff") { exchange ->
                val bytes = response("latest.kt").toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val firstRead = AtomicBoolean(true)
            val started = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            lateinit var panel: SessionFilesPanel
            lateinit var controller: SessionReviewController
            onEdt {
                panel = SessionFilesPanel(project)
                controller = SessionReviewController(
                    project,
                    panel,
                    readConnection = {
                        if (firstRead.getAndSet(false)) {
                            started.countDown()
                            try {
                                CountDownLatch(1).await(10, TimeUnit.SECONDS)
                            } catch (e: InterruptedException) {
                                interrupted.countDown()
                                throw e
                            }
                        }
                        ApiResult.Success(connection(port))
                    },
                    events = MutableSharedFlow(),
                )
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                selector(panel).selectedIndex = 1
                controller.selectSession(session("first"))
            }
            awaitCondition { started.count == 0L }
            onEdt { controller.selectSession(session("second")) }
            awaitCondition { interrupted.count == 0L }
            awaitIdle(panel, "latest.kt")
        }
    }

    fun testDeletedFilesHaveAnEmptyAfterSnapshotButUnavailableTextOpensNoDiff() {
        installDiffOpening()
        val deleted = SessionFileChange(
            "missing/deleted.kt", "--- a/missing/deleted.kt\n+++ b/missing/deleted.kt\n@@ -1 +0,0 @@\n-old\n",
            0, 1, SessionFileStatus.DELETED,
        )
        val unavailable = SessionFileChange("unavailable.bin", "", 0, 0, SessionFileStatus.MODIFIED)
        lateinit var panel: SessionFilesPanel
        onEdt {
            panel = SessionFilesPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.selectSession(session("selected"))
            panel.showChanges(listOf(deleted, unavailable))
            openDiff(panel)
        }
        awaitIdle(panel)
        onEdt {
            val request = panel.openDiffFiles().single().request as ContentDiffRequest
            val contents = request.contents.map { it as DocumentContent }
            assertEquals(listOf("old\n", ""), contents.map { it.document.text })
            assertTrue(contents.all { !it.document.isWritable && it.navigatable == null })
            openDiff(panel, 1)
        }
        awaitIdle(panel)
        onEdt {
            assertEquals(1, panel.openDiffFiles().size)
        }
    }

    fun testJumpToSourceUsesSessionGitRootAndRejectsMissingDeletedAndEscapingPaths() {
        val temp = Files.createTempDirectory("relay-source-navigation")
        Disposer.register(testRootDisposable) { FileUtil.delete(temp.toFile()) }
        val root = Files.createDirectory(temp.resolve("repo"))
        Files.writeString(root.resolve(".git"), "gitdir: worktree")
        Files.createDirectory(root.resolve("module"))
        val sourcePath = Files.writeString(root.resolve("module/Example.kt"), "current\n")
        val outside = Files.writeString(temp.resolve("outside.kt"), "private\n")
        onEdt {
            val source = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(sourcePath))
            checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outside))
            val panel = SessionFilesPanel(project)
            Disposer.register(testRootDisposable, panel)
            panel.selectSession(SessionListItem("selected", "Review", source.parent.path))
            val list = fileList(panel)
            val jump = ActionUtil.getActions(list).single { it.templatePresentation.text == "Jump to Source" }

            fun select(path: String, status: SessionFileStatus = SessionFileStatus.MODIFIED): Boolean {
                panel.showChanges(listOf(SessionFileChange(path, "", 0, 0, status)))
                list.selectedIndex = 0
                val event = TestActionEvent.createTestEvent(jump, DataContext.EMPTY_CONTEXT)
                jump.update(event)
                return event.presentation.isEnabled
            }

            assertTrue("Source navigation must work without historical text", select("module/Example.kt"))
            jump.actionPerformed(TestActionEvent.createTestEvent(jump, DataContext.EMPTY_CONTEXT))
            assertTrue(FileEditorManager.getInstance(project).isFileOpen(source))
            assertFalse(select("module/missing.kt"))
            assertFalse(select("module/Example.kt", SessionFileStatus.DELETED))
            assertFalse(select(source.path))
            assertFalse(select("../outside.kt"))
            assertFalse(select("invalid\u0000.kt"))
        }
    }

    fun testInlineDiffAlwaysUsesLatestTurnAndResolvesPathsFromGitRoot() {
        val root = Files.createTempDirectory("relay-inline-panel-test")
        Disposer.register(testRootDisposable) { FileUtil.delete(root.toFile()) }
        Files.createDirectory(root.resolve(".git"))
        val directory = Files.createDirectory(root.resolve("module")).toString()
        val path = Files.writeString(root.resolve("module/Example.kt"), "new\n")
        onEdt {
            OpenCodeSettings.getInstance(project).inlineDiffEnabled = true
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            myFixture.configureFromExistingVirtualFile(file)
            val factory = EditorFactory.getInstance()
            val codeEditor = factory.createEditor(myFixture.editor.document, project, EditorKind.MAIN_EDITOR)
            Disposer.register(testRootDisposable) { factory.releaseEditor(codeEditor) }
        }
        withTestServer { server, port ->
            val latestPatch = AtomicReference("@@ -1 +1 @@\n-old\n+new\n")
            val queries = CopyOnWriteArrayList<String>()
            server.createContext("/api/session") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty()
                val body = if (exchange.requestURI.path.endsWith("/message")) {
                    val anchor = if (query.contains("order=asc")) "first" else "latest"
                    """{"data":[{"id":"$anchor","type":"user"}],"cursor":{}}"""
                } else {
                    queries.add(query)
                    if (query.contains("from=first")) response("whole-only.kt")
                    else response("module/Example.kt", latestPatch.get())
                }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 64)
            lateinit var panel: SessionFilesPanel
            onEdt {
                panel = SessionFilesPanel(project)
                val controller = SessionReviewController(project, panel, { ApiResult.Success(connection(port, directory)) }, events)
                Disposer.register(testRootDisposable, panel)
                Disposer.register(testRootDisposable, controller)
                controller.selectSession(SessionListItem("selected", "Review", directory))
            }
            awaitIdle(panel, "whole-only.kt")
            awaitDeletedText("old")
            onEdt { selector(panel).selectedIndex = 1 }
            awaitIdle(panel, "module/Example.kt")
            queries.clear()
            latestPatch.set("@@ -1 +1 @@\n-older\n+new\n")
            val tool = OpenCodeEvent("session.tool.success", JsonObject().apply {
                addProperty("sessionID", "selected")
            }, directory)
            onEdt {
                repeat(16) { assertTrue(events.tryEmit(tool)) }
            }
            // Per-tool events must update inline before the execution's completion event arrives.
            awaitDeletedText("older")
            awaitIdle(panel, "module/Example.kt")
            assertEquals("A burst should produce one refresh per view", listOf("", "from=latest&to=latest"), queries.sorted())
        }
    }

    private fun stepEvent() = OpenCodeEvent("session.step.ended", JsonObject().apply {
        addProperty("sessionID", "selected")
        addProperty("assistantMessageID", "step")
        add("files", JsonArray().apply { add("agent.kt") })
    }, project.basePath)

    private fun filePaths(panel: SessionFilesPanel) = fileList(panel).model.let { model ->
        (0 until model.size).map { model.getElementAt(it).file }
    }

    private fun awaitDeletedText(text: String) = awaitCondition {
        EditorFactory.getInstance().allEditors.any {
            it.project == project && it.isViewer && it.document.text == text
        }
    }

    private fun session(id: String) = SessionListItem(id, "Review", project.basePath!!)
    private fun connection(port: Int, directory: String = project.basePath!!) =
        OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", directory, null)

    private fun response(
        file: String,
        hunk: String = "@@ -1 +1 @@\n-old\n+new\n",
        additions: Int = 1,
        deletions: Int = 1,
    ) =
        JsonObject().apply {
            add("data", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("file", file)
                    addProperty("patch", "--- a/$file\n+++ b/$file\n$hunk")
                    addProperty("additions", additions)
                    addProperty("deletions", deletions)
                    addProperty("status", "modified")
                })
            })
        }.toString()

    @Suppress("UNCHECKED_CAST")
    private fun fileList(panel: SessionFilesPanel) =
        UIUtil.findComponentsOfType(panel, JList::class.java).single() as JList<SessionFileChange>

    private fun selector(panel: SessionFilesPanel) = UIUtil.findComponentsOfType(panel, ComboBox::class.java).single()
    private fun refreshAction(panel: SessionFilesPanel) = UIUtil.findComponentsOfType(panel, JPanel::class.java)
        .filterIsInstance<ActionToolbar>().single().actionGroup.getChildren(null).single { it.templatePresentation.text == "Refresh" }

    private fun refresh(panel: SessionFilesPanel) = refreshAction(panel).let {
        it.actionPerformed(TestActionEvent.createTestEvent(it, DataContext.EMPTY_CONTEXT))
    }

    private fun awaitIdle(panel: SessionFilesPanel, expectedFile: String? = null) = awaitCondition {
        val action = refreshAction(panel)
        val event = TestActionEvent.createTestEvent(action, DataContext.EMPTY_CONTEXT)
        action.update(event)
        event.presentation.isEnabled && (expectedFile == null || filePaths(panel).firstOrNull() == expectedFile)
    }
}

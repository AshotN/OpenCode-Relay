package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.ashotn.opencode.relay.api.session.SessionFileStatus
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.datatransfer.DataFlavor
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SessionInlineDiffTest : BasePlatformTestCase() {
    private lateinit var codeEditor: Editor

    fun testMovingOutsideTheProjectClearsInlineWithoutReadingHistory() {
        val directory = openLocalFile("new\n")
        val elsewhere = Files.createTempDirectory("relay-inline-other-repo")
        Files.createDirectory(elsewhere.resolve(".git"))
        Disposer.register(testRootDisposable) { FileUtil.delete(elsewhere.toFile()) }
        val requested = AtomicBoolean()
        withTestServer { server, port ->
            server.createContext("/api/session") { exchange ->
                requested.set(true)
                val body = if (exchange.requestURI.path.endsWith("/message")) {
                    """{"data":[{"id":"old","type":"user"}],"cursor":{}}"""
                } else response("--- a/Example.kt\n+++ b/Example.kt\n@@ -1 +1 @@\n-old\n+new\n")
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            lateinit var inline: SessionInlineDiff
            onEdt {
                inline = SessionInlineDiff(project) { ApiResult.Success(connection(port, directory)) }
                Disposer.register(testRootDisposable, inline)
                inline.selectSession(SessionListItem("selected", "Review", directory))
                inline.refresh()
            }
            awaitRefresh(inline)
            onEdt {
                assertTrue(hasMarkup())
                requested.set(false)
                inline.selectSession(SessionListItem("selected", "Review", elsewhere.toString()))
                inline.refresh()
            }
            awaitRefresh(inline)
            onEdt {
                assertFalse(hasMarkup())
                assertFalse(requested.get())
            }
        }
    }

    fun testDeletedTextCanBeCopiedButIsReadOnly() {
        onEdt {
            assertTrue(ApplicationManager.getApplication().isHeadlessEnvironment)
            myFixture.configureByText("Example.kt", "current()\n")
            val owner = Disposer.newDisposable()
            try {
                addDeletedLines(myFixture.editor, InlineHunk(0, 0, "\tfirst()\n  second()\n"), owner)
                val viewer = deletedViewers().single() as EditorEx
                assertTrue(viewer.contentComponent.isFocusable)
                assertFalse(viewer.isRendererMode)
                assertFalse(viewer.document.isWritable)
                viewer.selectionModel.setSelection(0, viewer.document.textLength)
                val context = SimpleDataContext.builder()
                    .add(CommonDataKeys.EDITOR, viewer)
                    .add(CommonDataKeys.CARET, viewer.caretModel.currentCaret)
                    .add(CommonDataKeys.PROJECT, project)
                    .build()
                assertTrue(viewer.copyProvider.isCopyEnabled(context))
                viewer.copyProvider.performCopy(context)
                assertEquals("\tfirst()\n  second()", CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor))
            } finally {
                Disposer.dispose(owner)
            }
        }
    }

    fun testRefreshKeepsMarkupUntilClearingSelectionCancelsTheRead() {
        val directory = openLocalFile("new\n")
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val patch = "--- a/Example.kt\n+++ b/Example.kt\n@@ -1 +1 @@\n-old\n+new\n"
        lateinit var inline: SessionInlineDiff
        withTestServer { server, port ->
            server.createContext("/api/session") { exchange ->
                val response = if (exchange.requestURI.path.endsWith("/message")) {
                    """{"data":[{"id":"anchor","type":"user"}],"cursor":{}}"""
                } else response(patch)
                val bytes = response.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            onEdt {
                val firstRead = AtomicBoolean(true)
                inline = SessionInlineDiff(project) {
                    if (!firstRead.getAndSet(false)) {
                        started.countDown()
                        try {
                            CountDownLatch(1).await(10, TimeUnit.SECONDS)
                            error("Obsolete read was not cancelled")
                        } catch (e: InterruptedException) {
                            interrupted.countDown()
                            throw e
                        }
                    }
                    ApiResult.Success(connection(port, directory))
                }
                Disposer.register(testRootDisposable, inline)
                inline.selectSession(SessionListItem("selected", "Review", directory))
                inline.refresh()
            }
            awaitRefresh(inline)
            onEdt {
                inline.refresh()
                UIUtil.dispatchAllInvocationEvents()
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            onEdt {
                assertTrue(isGreen(0))
                assertEquals("old", deletedViewers().single().document.text)
                inline.selectSession(null)
                assertFalse(hasMarkup())
                assertTrue(deletedViewers().isEmpty())
            }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS))
        }
    }

    fun testUnsavedEditsStayNeutralAcrossSessionSwitchAndControllerReset() {
        val after = "connect(timeout = 30, retries = 2)\nready()\n"
        val current = "// local\nconnect(timeout = 30, retries = 3)\nready()\n"
        val directory = openLocalFile(after)
        val patch = "--- a/Example.kt\n+++ b/Example.kt\n@@ -1,2 +1,2 @@\n" +
                "-connect(timeout = 10, retries = 2)\n-waiting()\n+connect(timeout = 30, retries = 2)\n+ready()\n"
        lateinit var inline: SessionInlineDiff
        withTestServer { server, port ->
            server.createContext("/api/session") { exchange ->
                val body = if (exchange.requestURI.path.endsWith("/message")) {
                    """{"data":[{"id":"anchor","type":"user"}],"cursor":{}}"""
                } else {
                    val other = exchange.requestURI.path.contains("/other/")
                    response(if (other) patch.replace("timeout = 10", "timeout = 5") else patch)
                }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            fun createInline() = SessionInlineDiff(project) { ApiResult.Success(connection(port, directory)) }.also {
                Disposer.register(testRootDisposable, it)
                it.selectSession(SessionListItem("selected", "Review", directory))
                it.refresh()
            }

            onEdt { inline = createInline() }
            awaitRefresh(inline)
            onEdt {
                assertTrue(isGreen(after.indexOf("30")))
                assertFalse(FileDocumentManager.getInstance().isDocumentUnsaved(codeEditor.document))
                WriteCommandAction.runWriteCommandAction(project) { codeEditor.document.setText(current) }
            }
            awaitCondition { isGreen(current.indexOf("ready")) && !isGreen(current.indexOf("30")) }
            onEdt {
                assertFalse(isGreen(current.indexOf("3)")))
                assertFalse(isGreen(3))
                inline.selectSession(SessionListItem("other", "Other", directory))
                inline.refresh()
            }
            awaitRefresh(inline)
            onEdt {
                assertEquals("connect(timeout = 5, retries = 2)\nwaiting()", deletedViewers().single().document.text)
                Disposer.dispose(inline)
                assertFalse(hasMarkup())
                assertTrue(deletedViewers().isEmpty())
                inline = createInline()
            }
            awaitRefresh(inline)
            onEdt {
                assertTrue(isGreen(current.indexOf("ready")))
                assertFalse(isGreen(current.indexOf("30")))
                assertEquals("connect(timeout = 10, retries = 2)\nwaiting()", deletedViewers().single().document.text)
                assertEquals(current, codeEditor.document.text)
                assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(codeEditor.document))
            }
        }
    }

    fun testIndentationChangesKeepWholeLineGreenAndCorrectDeletionAnchors() {
        val diff = InlineFileDiff("header\n  ABC\n  DEF\nfooter\n", listOf(InlineHunk(1, 3, "old\n")))
        val current = "// local\nheader\n\tABC   \n    DEF\t\nfooter\n"
        val review = checkNotNull(diff.mapTo(current))
        assertEquals(listOf(TextRange(current.indexOf('\t'), current.indexOf("footer"))), review.additions)
        assertEquals(listOf(InlineHunk(2, 2, "old\n")), review.deletions)

        val edited = current.replace("ABC", "A BC")
        val editedReview = checkNotNull(diff.mapTo(edited))
        assertEquals(listOf(TextRange(edited.indexOf("    DEF"), edited.indexOf("footer"))), editedReview.additions)
        assertEquals(review.deletions, editedReview.deletions)
    }

    fun testReorderedProductsDoNotBorrowGreenFromAnotherRecordedRow() {
        // Rows/order from sandbox commit c4762a7, followed by the reported ID sort and local moves.
        val rows = """
            { id: 1, name: "Laptop", price: 999.0, category: "electronics", inStock: true },
            { id: 4, name: "Keyboard", price: 89.0, category: "electronics", inStock: true },
            { id: 3, name: "Headphones", price: 129.99, category: "electronics", inStock: false },
            { id: 5, name: "Mouse", price: 15.0, category: "electronics", inStock: true },
            { id: 6, name: "Monitor", price: 199.99, category: "electronics", inStock: true },
            { id: 7, name: "Smartwatch", price: 299.0, category: "electronics", inStock: false },
            { id: 8, name: "Modem", price: 59.99, category: "electronics", inStock: true },
            { id: 9, name: "Chocolate Bar", price: 2.49, category: "food", inStock: true },
            { id: 10, name: "Coffee Beans", price: 12.99, category: "food", inStock: false },
            { id: 13, name: "Banana", price: 0.59, category: "food", inStock: true },
            { id: 11, name: "Office Chair", price: 189.0, category: "electronics", inStock: true },
            { id: 12, name: "GPU", price: 749.99, category: "electronics", inStock: true },
        """.trimIndent().lines().map { "  $it\n" }
        fun products(order: List<Int>) = "const products: Product[] = [\n" + order.joinToString("") { rows[it] } + "];\n"
        val before = products(rows.indices.toList())
        val after = products(listOf(0, 2, 1, 3, 4, 5, 6, 7, 8, 10, 11, 9))
        val current = products(listOf(0, 1, 2, 3, 4, 5, 9, 6, 10, 8, 11, 7))
        val patch = "--- a/Example.ts\n+++ b/Example.ts\n@@ -1,14 +1,14 @@\n" +
                before.lines().dropLast(1).joinToString("") { "-$it\n" } +
                after.lines().dropLast(1).joinToString("") { "+$it\n" }
        val diff = checkNotNull(InlineFileDiff.from(SessionFileChange("Example.ts", patch, 14, 14, SessionFileStatus.MODIFIED)))
        val review = checkNotNull(diff.mapTo(current))
        val chocolateStart = current.indexOf(rows[7])
        assertTrue(
            "Chocolate Bar was not a recorded addition; Banana's shared fields must not colour it green: ${review.additions}",
            review.additions.none { it.startOffset < chocolateStart + rows[7].length && it.endOffset > chocolateStart },
        )
        assertTrue("Recorded deletions remain visible", review.deletions.isNotEmpty())
    }

    fun testEndOfFileDeletionAndLineEndingsPreserveRemovedWhitespace() {
        val change = SessionFileChange(
            "Example.kt",
            "--- a/Example.kt\n+++ b/Example.kt\n@@ -1,3 +1 @@\n kept\r\n-\t  removed\r\n-    last\n\\ No newline at end of file\n",
            0, 2, SessionFileStatus.MODIFIED,
        )
        val diff = checkNotNull(InlineFileDiff.from(change))
        assertEquals("kept\n", diff.after)
        val hunk = checkNotNull(diff.mapTo(diff.after)).deletions.single()
        assertEquals("\t  removed\n    last", hunk.removedText)
    }

    private fun hasMarkup() = codeEditor.markupModel.allHighlighters.any {
        it.errorStripeTooltip == "OpenCode — Latest turn"
    }

    private fun isGreen(offset: Int) = codeEditor.markupModel.allHighlighters.any {
        it.errorStripeTooltip == "OpenCode — Latest turn" && it.targetArea == HighlighterTargetArea.EXACT_RANGE &&
                offset in it.startOffset until it.endOffset
    }

    private fun openLocalFile(text: String): String {
        val root = Files.createTempDirectory("relay-inline-test")
        Disposer.register(testRootDisposable) { FileUtil.delete(root.toFile()) }
        Files.createDirectory(root.resolve(".git"))
        val path = Files.writeString(root.resolve("Example.kt"), text)
        onEdt {
            OpenCodeSettings.getInstance(project).inlineDiffEnabled = true
            val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
            myFixture.configureFromExistingVirtualFile(file)
            val factory = EditorFactory.getInstance()
            codeEditor = factory.createEditor(myFixture.editor.document, project, EditorKind.MAIN_EDITOR)
            Disposer.register(testRootDisposable) { factory.releaseEditor(codeEditor) }
        }
        return root.toString()
    }

    private fun deletedViewers() = EditorFactory.getInstance().allEditors.filter {
        it.project == project && it.isViewer
    }

    private fun connection(port: Int, directory: String) =
        OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", directory, null)

    private fun response(patch: String) = JsonObject().apply {
        add("data", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("file", "Example.kt")
                addProperty("patch", patch)
                addProperty("additions", 1)
                addProperty("deletions", 1)
                addProperty("status", "modified")
            })
        })
    }.toString()

    private fun awaitRefresh(inline: SessionInlineDiff) {
        val refreshed = CompletableFuture.runAsync {
            runBlocking { withTimeout(10_000) { inline.awaitRefresh() } }
        }
        awaitCondition { refreshed.isDone }
        refreshed.get()
    }
}

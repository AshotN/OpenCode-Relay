package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.RenameSessionAction
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer as withHttpTestServer
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

class SessionsPanelTest : BasePlatformTestCase() {
    private val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 16)

    fun testMovedSessionStaysHiddenAfterStaleRefreshUntilShowAllProjects() {
        withTestServer { server, port ->
            val here = project.basePath!!
            val elsewhere = "/other/repo"
            val location = AtomicReference(here)
            val blockRoot = AtomicBoolean(false)
            val rootStarted = CountDownLatch(1)
            val releaseRoot = CountDownLatch(1)
            fun item(id: String, directory: String) = JsonObject().apply {
                addProperty("id", id)
                add("location", JsonObject().apply { addProperty("directory", directory) })
            }
            server.createContext("/api/session") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty()
                val body = when {
                    exchange.requestURI.path == "/api/session/moving" ->
                        """{"data":${item("moving", location.get())}}"""
                    answerHierarchyRead(exchange) -> return@createContext
                    else -> {
                        val rows = listOfNotNull(
                            item("moving", location.get()).takeIf { "directory=" !in query || location.get() == here },
                            item("other", here),
                        )
                        """{"data":[${rows.joinToString(",")}]}"""
                    }
                }
                if (blockRoot.getAndSet(false)) {
                    rootStarted.countDown()
                    check(releaseRoot.await(10, TimeUnit.SECONDS))
                }
                exchange.respond(body)
            }
            lateinit var panel: SessionsPanel
            lateinit var showAll: JButton
            val chosen = mutableListOf<String?>()
            onEdt {
                panel = showPanel(port)
                panel.onSessionChosen = { chosen.add(it?.id) }
            }
            awaitCondition { !panel.isBusy && ids(sessionList(panel)).size == 2 }
            onEdt {
                showAll = UIUtil.findComponentsOfType(panel, JButton::class.java).single { it.text == "Show all projects" }
                panel.handleTuiSessionChanged("moving")
                blockRoot.set(true)
                perform(sessionAction(panel, "Refresh"))
            }
            try {
                awaitCondition { rootStarted.count == 0L }
                onEdt {
                    location.set(elsewhere)
                    assertTrue(events.tryEmit(OpenCodeEvent("session.moved", JsonObject().apply {
                        addProperty("sessionID", "moving")
                        add("location", JsonObject().apply { addProperty("directory", elsewhere) })
                    }, here)))
                }
                awaitCondition { ids(sessionList(panel)) == listOf("other") && showAll.parent.isVisible }
            } finally {
                releaseRoot.countDown()
            }
            awaitCondition { !panel.isBusy && ids(sessionList(panel)) == listOf("other") && showAll.parent.isVisible }
            onEdt {
                assertNull(panel.selectedSession)
                showAll.doClick()
            }
            awaitCondition { !panel.isBusy && panel.selectedSession?.id == "moving" }
            onEdt {
                assertEquals(elsewhere, panel.selectedSession?.directory)
                assertFalse(showAll.parent.isVisible)
                assertTrue(chosen.isEmpty())
            }
        }
    }

    fun testColdStartWaitsQuietlyForTheServiceThenLoadsSessions() = withHierarchy { fixture ->
        val notifications = collectNotifications()
        val ready = AtomicBoolean()
        lateinit var panel: SessionsPanel
        onEdt {
            panel = SessionsPanel(project, events) {
                ApiResult.Success(if (ready.get()) connection(fixture.port, project.basePath!!) else null)
            }
            Disposer.register(testRootDisposable, panel)
            panel.setAreaVisible(true)
        }
        awaitCondition { !panel.isBusy }
        onEdt {
            assertTrue(notifications.isEmpty())
            ready.set(true)
            assertTrue(events.tryEmit(OpenCodeEvent("server.connected", JsonObject(), null)))
        }
        awaitCondition { ids(sessionList(panel)) == fixture.roots }
    }

    fun testDeleteConfirmsOriginalRowAndDistinguishesDeleteAndReloadFailures() {
        withTestServer { server, port ->
            val directory = project.basePath!!
            val rows =
                """{"data":[{"id":"first","location":{"directory":"$directory"}},{"id":"second/a ?","title":"Second","location":{"directory":"$directory"}}]}"""
            val deleteStatus = AtomicInteger(404)
            val listStatus = AtomicInteger(200)
            val deleted = CopyOnWriteArrayList<String>()
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                if (exchange.requestMethod == "DELETE") {
                    deleted.add(exchange.requestURI.toString())
                    assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                    exchange.sendResponseHeaders(deleteStatus.get(), -1)
                    exchange.close()
                } else {
                    exchange.respond(rows, listStatus.get())
                }
            }
            val notifications = collectNotifications()
            lateinit var panel: SessionsPanel
            lateinit var list: JTree
            lateinit var delete: AnAction
            lateinit var context: DataContext
            var answer = Messages.NO
            var switchDuringDialog = false
            TestDialogManager.setTestDialog({ message ->
                assertTrue(message.contains("Second") && message.contains("child sessions") && message.contains("not be reverted"))
                if (switchDuringDialog) panel.handleTuiSessionChanged("first")
                answer
            }, testRootDisposable)
            onEdt {
                panel = showPanel(port)
                list = sessionList(panel)
                delete = sessionAction(panel, "Delete Session")
                context = SimpleDataContext.getSimpleContext(RenameSessionAction.SESSIONS_PANEL, panel)
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                list.setSelectionRow(1)
                perform(delete, context)
                assertFalse(panel.isBusy)
                answer = Messages.YES
                switchDuringDialog = true
                perform(delete, context)
                assertFalse(panel.isBusy)
                switchDuringDialog = false
                list.setSelectionRow(1)
                perform(delete, context)
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                assertEquals(listOf("first", "second/a ?"), ids(list))
                assertEquals("second/a ?", list.selectedValue.id)
                assertEquals("Failed to delete session", notifications.single().title)
                deleteStatus.set(204)
                listStatus.set(500)
                perform(delete, context)
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                assertEquals(List(2) { "/api/session/second%2Fa%20%3F" }, deleted)
                assertEquals(listOf("first"), ids(list))
                assertTrue(list.isSelectionEmpty)
                assertEquals("Failed to refresh sessions", notifications.last().title)
            }
        }
    }

    fun testResetAndDisposalCancelRenameBeforeItWrites() {
        withTestServer { server, port ->
            val directory = project.basePath!!
            val writes = AtomicInteger()
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                if (exchange.requestMethod == "PATCH") writes.incrementAndGet()
                exchange.respond("""{"data":[{"id":"session","location":{"directory":"$directory"}}]}""")
            }
            lateinit var panel: SessionsPanel
            for (dispose in listOf(false, true)) {
                val started = CountDownLatch(1)
                val interrupted = CountDownLatch(1)
                val blockRename = AtomicBoolean()
                onEdt {
                    panel = SessionsPanel(project, events) {
                        if (blockRename.get()) {
                            started.countDown()
                            try {
                                CountDownLatch(1).await(10, TimeUnit.SECONDS)
                            } catch (e: InterruptedException) {
                                interrupted.countDown()
                                throw e
                            }
                        }
                        ApiResult.Success(connection(port, directory))
                    }
                    Disposer.register(testRootDisposable, panel)
                    panel.setAreaVisible(true)
                }
                awaitCondition { !panel.isBusy }
                onEdt {
                    sessionList(panel).setSelectionRow(0)
                    blockRename.set(true)
                    panel.renameSession(panel.selectedSession!!, "Renamed")
                }
                awaitCondition { started.count == 0L }
                onEdt {
                    if (dispose) Disposer.dispose(panel) else panel.reset()
                }
                awaitCondition { interrupted.count == 0L && !panel.isBusy }
                assertEquals(0, writes.get())
            }
        }
    }

    fun testNewSessionIsCreatedOnceAndStaysSelectedIfReloadFails() {
        withTestServer { server, port ->
            val directory = project.basePath!!
            val createdIn = CopyOnWriteArrayList<String>()
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                if (exchange.requestMethod == "POST") {
                    assertEquals("/api/session", exchange.requestURI.toString())
                    assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                    val body = JsonParser.parseReader(exchange.requestBody.reader()).asJsonObject
                    createdIn.add(body.getAsJsonObject("location").get("directory").asString)
                    exchange.respond("""{"data":{"id":"new","location":{"directory":"$directory"}}}""")
                } else {
                    exchange.respond("""{"data":[]}""", if (createdIn.isEmpty()) 200 else 500)
                }
            }
            val notifications = collectNotifications()
            lateinit var panel: SessionsPanel
            val choices = mutableListOf<String?>()
            onEdt {
                panel = showPanel(port)
                panel.onSessionChosen = { choices.add(it?.id) }
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                panel.createSession()
                panel.createSession()
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                assertEquals(listOf(directory), createdIn)
                assertEquals("new", sessionList(panel).selectedValue.id)
                assertEquals(listOf("new"), choices)
                assertEquals("Failed to refresh sessions", notifications.single().title)
            }
        }
    }

    fun testStaleRefreshDoesNotUndoLiveRenameOrDeletion() {
        withTestServer { server, port ->
            val directory = project.basePath!!
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockNext = AtomicBoolean(false)
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                val body = """{"data":[${
                    listOf("first", "selected", "deleted").joinToString(",") {
                        """{"id":"$it","title":"Old","location":{"directory":"$directory"}}"""
                    }
                }]}"""
                if (blockNext.getAndSet(false)) {
                    started.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                exchange.respond(body)
            }
            lateinit var panel: SessionsPanel
            lateinit var list: JTree
            val choices = mutableListOf<String?>()
            onEdt {
                panel = showPanel(port)
                list = sessionList(panel)
                panel.onSessionChosen = { choices.add(it?.id) }
            }
            awaitCondition { list.rows.size == 3 && !panel.isBusy }
            try {
                onEdt {
                    list.setSelectionRow(1)
                    choices.clear()
                    blockNext.set(true)
                    perform(sessionAction(panel, "Refresh"))
                }
                awaitCondition { started.count == 0L }
                onEdt {
                    emitSessionEvent("session.deleted", "selected", "/foreign")
                    assertTrue(events.tryEmit(OpenCodeEvent("session.renamed", JsonObject().apply {
                        addProperty("sessionID", "selected")
                        addProperty("title", "Manual")
                    }, null)))
                    emitSessionEvent("session.deleted", "deleted", null)
                }
                awaitCondition { ids(list) == listOf("first", "selected") && panel.selectedSession?.title == "Manual" }
            } finally {
                release.countDown()
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                assertEquals(listOf("first", "selected"), ids(list))
                assertEquals("Manual", panel.selectedSession?.title)
                assertTrue(choices.isEmpty())
            }
        }
    }

    fun testLateCreationFollowsOnlyTheCurrentTuiSelection() {
        withTestServer { server, port ->
            val directory = project.basePath!!
            fun row(id: String) = """{"id":"$id","location":{"directory":"$directory"}}"""
            val rows = AtomicReference("""{"data":[${row("recent")}]}""")
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                exchange.respond(rows.get())
            }
            lateinit var panel: SessionsPanel
            lateinit var list: JTree
            val commands = mutableListOf<String?>()
            onEdt {
                panel = showPanel(port)
                list = sessionList(panel)
                panel.onSessionChosen = { commands.add(it?.id) }
            }
            awaitCondition { !panel.isBusy }
            for (choice in listOf("follow", "home", "local")) {
                val sessionId = "new_$choice"
                onEdt {
                    // Native reports the optimistic route before server creation finishes.
                    panel.handleTuiSessionChanged(sessionId)
                    assertNull(panel.selectedSession)
                    when (choice) {
                        "home" -> panel.handleTuiSessionChanged(null)
                        "local" -> list.setSelectionRow(0)
                    }
                    rows.set("""{"data":[${row("recent")},${row(sessionId)}]}""")
                    emitSessionEvent("session.created", sessionId, directory)
                }
                awaitCondition { !panel.isBusy && sessionId in ids(list) }
                onEdt {
                    val expected = when (choice) {
                        "follow" -> sessionId
                        "local" -> "recent"
                        else -> null
                    }
                    assertEquals(expected, panel.selectedSession?.id)
                    if (choice == "local") assertEquals(listOf("recent"), commands)
                    else assertTrue(commands.isEmpty())
                }
            }
        }
    }

    fun testActivityEventsOverrideAnOlderSnapshot() {
        withHttpTestServer { server, port ->
            val directory = project.basePath!!
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val rows =
                """{"data":[{"id":"active","location":{"directory":"$directory"}},{"id":"pending","location":{"directory":"$directory"}},{"id":"untouched","location":{"directory":"$directory"}}]}"""
            server.createContext("/api/session") { exchange ->
                if (answerHierarchyRead(exchange)) return@createContext
                exchange.respond(rows)
            }
            server.createContext("/api/session/active") { exchange ->
                assertEquals("Basic test", exchange.requestHeaders.getFirst("Authorization"))
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                exchange.respond("""{"data":{"active":{"type":"running"},"untouched":{"type":"running"}}}""")
            }
            lateinit var panel: SessionsPanel
            lateinit var list: JTree
            onEdt {
                panel = showPanel(port)
                list = sessionList(panel)
            }
            try {
                awaitCondition { started.count == 0L }
                onEdt {
                    emitSessionEvent("session.execution.started", "pending", directory)
                    emitSessionEvent("session.execution.succeeded", "active", directory)
                }
                awaitCondition { list.rows[0].isRunning == false }
            } finally {
                release.countDown()
            }
            awaitCondition { !panel.isBusy }
            onEdt {
                assertEquals(listOf(false, true, true), list.rows.map { it.isRunning })
            }
        }
    }

    fun testReconnectClearsReviewOfADeletedChildInACollapsedBranch() {
        withHierarchy { fixture ->
            lateinit var panel: SessionsPanel
            lateinit var tree: JTree
            var reviewedId: String? = null
            val choices = mutableListOf<String?>()
            onEdt {
                panel = showPanel(fixture.port)
                panel.onSelectionChanged = { reviewedId = it?.id }
                panel.onSessionChosen = { choices.add(it?.id) }
                tree = sessionList(panel)
            }
            awaitCondition { !panel.isBusy && canExpand(tree, 0) }
            onEdt { tree.expandRow(0) }
            awaitCondition { tree.rowCount == 4 }
            onEdt {
                tree.setSelectionRow(1)
                assertEquals(listOf("child"), choices)
                choices.clear()
                tree.collapseRow(0)
                assertEquals("child", reviewedId)

                // Delete externally during the event gap: no session.deleted notification reaches the panel.
                fixture.children["parent"] = listOf("sibling")
                assertTrue(events.tryEmit(OpenCodeEvent("server.connected", JsonObject(), null)))
            }
            awaitCondition { !panel.isBusy && panel.selectedSession == null && reviewedId == null }
            onEdt {
                assertEquals(listOf("parent", "leaf"), visibleIds(tree))
                assertTrue(choices.isEmpty())
            }
        }
    }

    fun testDeletingParentClearsSelectionOfNewlyCreatedChild() {
        withHierarchy { fixture ->
            lateinit var panel: SessionsPanel
            lateinit var tree: JTree
            val choices = mutableListOf<String?>()
            onEdt {
                panel = showPanel(fixture.port)
                panel.onSessionChosen = { choices.add(it?.id) }
                tree = sessionList(panel)
            }
            awaitCondition { !panel.isBusy && canExpand(tree, 0) }
            onEdt { tree.expandRow(0) }
            awaitCondition { tree.rowCount == 4 }
            onEdt {
                fixture.children["parent"] = listOf("new", "child", "sibling")
                assertTrue(events.tryEmit(OpenCodeEvent("session.created", JsonObject().apply {
                    addProperty("sessionID", "new")
                    addProperty("parentID", "parent")
                }, project.basePath)))
            }
            awaitCondition { "new" in visibleIds(tree) }
            onEdt {
                tree.setSelectionRow(1)
                assertEquals("new", panel.selectedSession?.id)
                choices.clear()
                emitSessionEvent("session.deleted", "parent", null)
            }
            awaitCondition { visibleIds(tree) == listOf("leaf") }
            onEdt {
                assertNull(panel.selectedSession)
                assertTrue(choices.isEmpty())
            }
        }
    }

    fun testTuiRevealsAnOlderSessionOutsideTheRootPageWithoutEcho() {
        withHierarchy { fixture ->
            fixture.children["older-root"] = listOf("older-parent")
            fixture.children["older-parent"] = listOf("older-child")
            lateinit var panel: SessionsPanel
            lateinit var tree: JTree
            val choices = mutableListOf<String?>()
            onEdt {
                panel = showPanel(fixture.port)
                panel.onSessionChosen = { choices.add(it?.id) }
                tree = sessionList(panel)
            }
            awaitCondition { !panel.isBusy && tree.rowCount == 2 }
            onEdt { panel.handleTuiSessionChanged("older-child") }
            awaitCondition { panel.selectedSession?.id == "older-child" }
            onEdt {
                assertEquals(listOf("parent", "leaf", "older-root", "older-parent", "older-child"), visibleIds(tree))
                assertTrue(choices.isEmpty())
            }
        }
    }

    fun testPinChangesReorderSiblingsWithoutLosingSelectionOrExpansion() = withHierarchy { fixture ->
        val pins = MutableStateFlow(setOf("leaf", "sibling"))
        lateinit var panel: SessionsPanel
        lateinit var tree: JTree
        val choices = mutableListOf<String?>()
        onEdt {
            panel = SessionsPanel(project, events, pins) {
                ApiResult.Success(connection(fixture.port, project.basePath!!))
            }
            Disposer.register(testRootDisposable, panel)
            panel.onSessionChosen = { choices.add(it?.id) }
            tree = sessionList(panel)
            panel.setAreaVisible(true)
        }
        awaitCondition { !panel.isBusy && ids(tree) == listOf("leaf", "parent") && canExpand(tree, 1) }
        onEdt { tree.expandRow(1) }
        awaitCondition { tree.rowCount == 4 }
        onEdt {
            assertEquals(listOf("leaf", "parent", "sibling", "child"), visibleIds(tree))
            tree.setSelectionRow(3)
            choices.clear()
            pins.value = emptySet()
        }
        awaitCondition { ids(tree) == fixture.roots }
        onEdt {
            assertEquals(listOf("parent", "child", "sibling", "leaf"), visibleIds(tree))
            assertEquals("child", tree.selectedValue.id)
            assertTrue(choices.isEmpty())
        }
    }

    private fun withTestServer(block: (HttpServer, Int) -> Unit) = withHttpTestServer { server, port ->
        server.createContext("/api/session/active") { exchange ->
            exchange.respond("""{"data":{}}""")
        }
        block(server, port)
    }

    private fun HttpExchange.respond(text: String, status: Int = 200) {
        val body = text.toByteArray()
        sendResponseHeaders(status, body.size.toLong())
        responseBody.use { it.write(body) }
    }

    private fun showPanel(port: Int): SessionsPanel {
        val panel = SessionsPanel(project, events) { ApiResult.Success(connection(port, project.basePath!!)) }
        Disposer.register(testRootDisposable, panel)
        panel.setAreaVisible(true)
        return panel
    }

    private class Hierarchy(val port: Int, val directory: String) {
        val roots = listOf("parent", "leaf")
        val children = java.util.concurrent.ConcurrentHashMap<String, List<String>>().apply {
            put("parent", listOf("child", "sibling"))
        }

        fun row(id: String): String {
            val parent = children.entries.firstOrNull { id in it.value }?.key
            return """{"id":"$id","parentID":${parent?.let { "\"$it\"" } ?: "null"},"location":{"directory":"$directory"}}"""
        }
    }

    private fun withHierarchy(block: (Hierarchy) -> Unit) = withTestServer { server, port ->
        val fixture = Hierarchy(port, project.basePath!!)
        server.createContext("/api/session") { exchange ->
            if (exchange.requestURI.path != "/api/session") {
                val id = exchange.requestURI.path.substringAfterLast('/')
                val known = id in fixture.roots || fixture.children.containsKey(id) || fixture.children.values.any { id in it }
                if (known) exchange.respond("""{"data":${fixture.row(id)}}""") else exchange.respond("Not found", 404)
            } else {
                val parent = exchange.requestURI.query.substringAfter("parentID=").substringBefore('&')
                val rows = if (parent == "null") fixture.roots else fixture.children[parent].orEmpty()
                exchange.respond("""{"data":[${rows.joinToString(",") { fixture.row(it) }}],"cursor":{"next":null}}""")
            }
        }
        block(fixture)
    }

    private fun canExpand(tree: JTree, row: Int) =
        row < tree.rowCount && !tree.model.isLeaf(tree.getPathForRow(row).lastPathComponent)

    private fun visibleIds(tree: JTree) = (0 until tree.rowCount).map {
        ((tree.getPathForRow(it).lastPathComponent as DefaultMutableTreeNode).userObject as SessionListItem).id
    }

    private fun emitSessionEvent(type: String, id: String, directory: String?) {
        assertTrue(events.tryEmit(OpenCodeEvent(type, JsonObject().apply {
            addProperty("sessionID", id)
        }, directory)))
    }

    private fun connection(port: Int, directory: String) =
        OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", directory, "Basic test")

    private fun collectNotifications(): List<Notification> {
        val notifications = mutableListOf<Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                notifications.add(notification)
            }
        })
        return notifications
    }

    private fun sessionList(panel: SessionsPanel): JTree =
        UIUtil.findComponentsOfType(panel, JTree::class.java).single()

    private val JTree.rows: List<SessionListItem>
        get() = (model.root as DefaultMutableTreeNode).children().asSequence()
            .map { (it as DefaultMutableTreeNode).userObject as SessionListItem }.toList()

    private val JTree.selectedValue: SessionListItem
        get() = (lastSelectedPathComponent as DefaultMutableTreeNode).userObject as SessionListItem

    private fun ids(tree: JTree): List<String> = tree.rows.map { it.id }

    private fun answerHierarchyRead(exchange: HttpExchange): Boolean {
        if (exchange.requestMethod != "GET" || exchange.requestURI.path == "/api/session/active") return false
        val query = exchange.requestURI.rawQuery.orEmpty()
        val childRead = "parentID=" in query && "parentID=null" !in query
        val lookup = exchange.requestURI.path != "/api/session"
        if (!childRead && !lookup) return false
        if (lookup) exchange.respond("Not found", 404) else exchange.respond("""{"data":[],"cursor":{"next":null}}""")
        return true
    }

    private fun sessionAction(panel: SessionsPanel, text: String): AnAction =
        UIUtil.findComponentsOfType(panel, JPanel::class.java).filterIsInstance<ActionToolbar>()
            .single().actionGroup.getChildren(null).single { it.templatePresentation.text == text }

    private fun perform(action: AnAction, context: DataContext = DataContext.EMPTY_CONTEXT) =
        action.actionPerformed(TestActionEvent.createTestEvent(action, context))
}

package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.util.getStringOrNull
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.treeStructure.Tree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeExpansionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

internal class SessionTreeController(
    private val project: Project,
    private val events: SharedFlow<OpenCodeEvent>,
    private val pins: Flow<Set<String>>,
    private val readConnection: () -> ApiResult<OpenCodeConnection?>,
    private val updateActions: () -> Unit,
) : Disposable {
    enum class Existence { UNKNOWN, CHECKING, ABSENT, PRESENT, FAILED }
    enum class Children { NEEDS_LOAD, LOADING, LOADED, FAILED }
    class SessionNode(session: SessionListItem) : DefaultMutableTreeNode(session) {
        var session: SessionListItem
            get() = userObject as SessionListItem
            set(value) {
                userObject = value
            }
        var existence = Existence.UNKNOWN
        var childrenState = Children.NEEDS_LOAD
        var listOrder = 0L
    }

    private val root = DefaultMutableTreeNode()
    private val nodes = mutableMapOf<String, SessionNode>()
    private val expandedIds = mutableSetOf<String>()
    private val model = object : DefaultTreeModel(root) {
        override fun isLeaf(node: Any?): Boolean = when (node) {
            is SessionNode -> node.childCount == 0 && node.existence != Existence.PRESENT
            else -> false
        }
    }
    val sessions: Tree = object : Tree(model) {
        override fun removeDescendantSelectedPaths(path: TreePath?, includePath: Boolean): Boolean {
            val selectedPath = nodes[selectedId]?.let { TreePath(it.path) }
            if (includePath || path == selectedPath || selectedPath == null || path?.isDescendant(selectedPath) != true) {
                return super.removeDescendantSelectedPaths(path, includePath)
            }
            // Returning false prevents Swing/JetBrains Tree from promoting a hidden child to its parent.
            updateTree { clearSelection() }
            return false
        }
    }.apply {
        isRootVisible = false
        showsRootHandles = true
        visibleRowCount = 5
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        emptyText.text = "No sessions for this directory"
        putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var requestJob: Job? = null
    private var pendingSessionId: String? = null
    private var revealJob: Job? = null
    private var hierarchyScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.EDT)
    private val hierarchyPermits = Semaphore(4)
    private var generation = 0L
    private var connection: OpenCodeConnection? = null
    private var eventJob: Job? = null
    private var pinJob: Job? = null
    var pinnedIds: Set<String> = emptySet()
        private set

    private sealed interface ListUpdate {
        data class Renamed(val title: String) : ListUpdate
        data object Deleted : ListUpdate
    }

    // Events received during a list read override its older rows.
    private val listUpdates = mutableListOf<MutableMap<String, ListUpdate>>()
    private val parentChanges = mutableMapOf<String, Long>()
    private var creationVersion = 0L
    private var invalidatedAtVersion = 0L

    private data class Activity(val running: Boolean, val updatedAt: Long)

    private val activityEvents = mutableMapOf<String, Activity>()
    private var activeSnapshot: Set<String>? = null
    private var snapshotAt = Long.MIN_VALUE

    private enum class Mutation(val verb: String) { CREATE("create"), RENAME("rename"), DELETE("delete") }

    private var mutation: Mutation? = null
    var onSelectionChanged: (SessionListItem?) -> Unit = {}
    var onSessionChosen: (SessionListItem?) -> Unit = {}
    var onHiddenSessionChanged: (SessionListItem?) -> Unit = {}
    private var hiddenSession: SessionListItem? = null
    var allProjects = false
        private set
    private var replacingRows = false
    private var selectedId: String? = null
    val selectedSession: SessionListItem? get() = nodes[selectedId]?.session
    val isBusy: Boolean get() = requestJob?.isActive == true
    val isActive: Boolean get() = scope.isActive
    val isCreating: Boolean get() = isBusy && mutation == Mutation.CREATE
    val isRenaming: Boolean get() = isBusy && mutation == Mutation.RENAME
    val isDeleting: Boolean get() = isBusy && mutation == Mutation.DELETE

    private val api = SessionApiClient()
    private var initialLoadAttempted = false

    init {
        sessions.addTreeSelectionListener {
            updateActions()
            if (!replacingRows) {
                selectedId = (sessions.lastSelectedPathComponent as? SessionNode)?.session?.id
                cancelPendingSelection()
                setHiddenSession(null)
                onSelectionChanged(selectedSession)
                onSessionChosen(selectedSession)
            }
        }
        sessions.addTreeExpansionListener(object : TreeExpansionListener {
            override fun treeExpanded(event: TreeExpansionEvent) {
                if (replacingRows) return
                val node = event.path.lastPathComponent as? SessionNode ?: return
                expandedIds.add(node.session.id)
                loadChildren(node)
                syncTreeSelection()
            }

            override fun treeCollapsed(event: TreeExpansionEvent) {
                if (!replacingRows) (event.path.lastPathComponent as? SessionNode)?.let {
                    expandedIds.remove(it.session.id)
                }
            }
        })
    }

    fun setAreaVisible(visible: Boolean) {
        if (!visible) return
        if (pinJob == null) pinJob = scope.launch {
            pins.collect {
                if (pinnedIds != it) {
                    pinnedIds = it
                    rebuildTree()
                }
            }
        }
        if (eventJob == null) eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) subscription@{
            events.collect { event ->
                if (event.type == "server.connected") {
                    clearActivity()
                    invalidateHierarchy()
                    // Reconnect must read both the list and activity: SSE does not replay missed events.
                    val previous = requestJob
                    this@subscription.launch { previous?.join(); refresh() }
                    return@collect
                }
                if (event.type == "session.created") {
                    if (!allProjects && !event.isForDirectory(project.basePath)) return@collect
                    val parentId = event.data.getStringOrNull("parentID")
                    if (parentId == null) {
                        val previous = requestJob
                        this@subscription.launch { previous?.join(); refresh() }
                    } else {
                        parentChanges[parentId] = ++creationVersion
                        nodes[parentId]?.let { node ->
                            node.existence = Existence.PRESENT
                            if (node.childrenState != Children.LOADING) node.childrenState = Children.NEEDS_LOAD
                            model.nodeChanged(node)
                            if (parentId in expandedIds) loadChildren(node)
                        }
                    }
                    pendingSessionId?.let { loadSessionPath(it, reveal = true) }
                    return@collect
                }
                val id = event.data.getStringOrNull("sessionID") ?: return@collect
                if (event.type == "session.moved") {
                    val directory = event.movedDirectory ?: return@collect
                    if (!allProjects && id !in nodes && hiddenSession?.id != id && pendingSessionId != id &&
                        !event.isForDirectory(project.basePath) && !FileUtil.pathsEqual(directory, project.basePath)
                    ) return@collect
                    val selected = selectedSession ?: hiddenSession
                    nodes[id]?.let { node ->
                        node.session = node.session.copy(directory = directory)
                        if (!inScope(node.session)) removeFilteredRow(id)
                    }
                    if (selected?.id == id) {
                        val moved = selected.copy(directory = directory)
                        if (inScope(moved)) {
                            if (id in nodes) selectSessionRow(id) else pendingSessionId = id
                        } else {
                            cancelPendingSelection()
                            selectSessionRow(null)
                            setHiddenSession(moved)
                        }
                    }
                    invalidateHierarchy()
                    val previous = requestJob
                    this@subscription.launch { previous?.join(); refresh() }
                    return@collect
                }
                if (!allProjects && event.directory != null && !event.isForDirectory(project.basePath) &&
                    hiddenSession?.id != id
                ) return@collect
                if (event.type == "session.renamed") {
                    val title = event.data.getStringOrNull("title") ?: return@collect
                    listUpdates.forEach { updates ->
                        if (updates[id] != ListUpdate.Deleted) updates[id] = ListUpdate.Renamed(title)
                    }
                    nodes[id]?.session?.title = title
                    hiddenSession?.takeIf { it.id == id }?.let { setHiddenSession(it.copy(title = title)) }
                    sessions.repaint()
                    return@collect
                }
                if (event.type == "session.deleted") {
                    removeSessionRow(id)
                    return@collect
                }
                val running = when (event.type) {
                    "session.execution.started" -> true
                    "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> false
                    else -> return@collect
                }
                activityEvents[id] = Activity(running, System.nanoTime())
                nodes[id]?.session?.let(::applyActivity)
                sessions.repaint()
            }
        }
        if (!initialLoadAttempted) refresh()
    }

    fun reset() {
        requestJob?.cancel()
        eventJob?.cancel()
        eventJob = null
        pinJob?.cancel()
        pinJob = null
        pinnedIds = emptySet()
        cancelPendingSelection()
        invalidateHierarchy()
        initialLoadAttempted = false
        listUpdates.clear()
        parentChanges.clear()
        activityEvents.clear()
        activeSnapshot = null
        nodes.clear()
        expandedIds.clear()
        root.removeAllChildren()
        setHiddenSession(null)
        selectSessionRow(null)
    }

    private fun inScope(session: SessionListItem) =
        allProjects || FileUtil.pathsEqual(session.directory, project.basePath)

    private fun setHiddenSession(session: SessionListItem?) {
        hiddenSession = session
        onHiddenSessionChanged(session)
    }

    fun setAllProjects(value: Boolean) {
        if (allProjects == value || mutation != null && isBusy) return
        val active = selectedSession ?: hiddenSession
        val target = selectedId ?: hiddenSession?.id ?: pendingSessionId
        allProjects = value
        if (active != null && !inScope(active)) setHiddenSession(active)
        requestJob?.cancel()
        nodes.clear()
        expandedIds.clear()
        root.removeAllChildren()
        selectSessionRow(null)
        pendingSessionId = target
        sessions.emptyText.text = if (value) "No sessions" else "No sessions for this directory"
        onHiddenSessionChanged(hiddenSession)
        refresh()
    }

    fun cancelPendingSelection() {
        pendingSessionId = null
        revealJob?.cancel()
        revealJob = null
    }

    fun handleTuiSessionChanged(sessionId: String?) {
        if (!scope.isActive || project.isDisposed) return
        if (sessionId != null && hiddenSession?.id == sessionId) return
        setHiddenSession(null)
        cancelPendingSelection()
        if (selectedSession?.id == sessionId) return
        if (sessionId != null && sessionId !in nodes) {
            pendingSessionId = sessionId
            selectSessionRow(null)
            loadSessionPath(sessionId, reveal = true)
        } else {
            selectSessionRow(sessionId, reveal = true)
        }
    }

    fun clearSelection() {
        setHiddenSession(null)
        cancelPendingSelection()
        selectSessionRow(null)
        onSessionChosen(null)
    }

    private fun selectSessionRow(sessionId: String?, reveal: Boolean = false) {
        selectedId = sessionId?.takeIf { it in nodes }
        if (selectedId != null) setHiddenSession(null)
        if (reveal) nodes[selectedId]?.path?.filterIsInstance<SessionNode>()?.dropLast(1)?.forEach {
            expandedIds.add(it.session.id)
        }
        rebuildTree()
        onSelectionChanged(selectedSession)
        updateActions()
        if (reveal) expandedIds.mapNotNull(nodes::get).forEach(::loadChildren)
    }

    private inline fun updateTree(action: () -> Unit) {
        val wasReplacing = replacingRows
        replacingRows = true
        try {
            action()
        } finally {
            replacingRows = wasReplacing
        }
    }

    private fun rebuildTree() = updateTree {
        root.preorderEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>().toList().forEach { parent ->
            parent.children().asSequence().filterIsInstance<SessionNode>()
                .sortedWith(compareBy<SessionNode> { it.session.id !in pinnedIds }.thenBy { it.listOrder })
                .toList().forEachIndexed { index, node -> parent.insert(node, index) }
        }
        model.reload()
        expandedIds.mapNotNull(nodes::get).filter { node ->
            node.path.filterIsInstance<SessionNode>().dropLast(1).all { it.session.id in expandedIds }
        }.sortedBy { it.level }.forEach {
            sessions.expandPath(TreePath(it.path))
        }
        syncTreeSelection()
    }

    private fun syncTreeSelection() = updateTree {
        val path = nodes[selectedId]?.let { TreePath(it.path) }
        if (path != null && sessions.isVisible(path)) sessions.selectionPath = path else sessions.clearSelection()
    }

    private fun invalidateHierarchy() {
        generation++
        invalidatedAtVersion = creationVersion
        hierarchyScope.cancel()
        hierarchyScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.EDT)
        revealJob = null
        connection = null
        nodes.values.forEach {
            it.existence = Existence.UNKNOWN
            it.childrenState = Children.NEEDS_LOAD
        }
    }

    fun refresh() {
        if (!scope.isActive || project.isDisposed || isBusy) return
        val initialLoad = !initialLoadAttempted
        initialLoadAttempted = true
        invalidateHierarchy()
        mutation = null
        requestJob = scope.launch {
            updateActions()
            loadSessions(initialLoad)
        }
    }

    private suspend fun loadSessions(initialLoad: Boolean = false) {
        val updates = mutableMapOf<String, ListUpdate>()
        listUpdates.add(updates)
        val readGeneration = generation
        val result = try {
            executeApiRequest("Unable to read project sessions") { connection ->
                api.listSessions(connection, allProjects).map { connection to it }
            }
        } finally {
            listUpdates.removeAll { it === updates }
        }
        if (project.isDisposed || readGeneration != generation) return
        // Native may still be starting; server.connected will trigger the next read.
        val waitingForService = initialLoad && result is ApiResult.Failure && result.error is ApiError.NetworkError
        if (!waitingForService) showSessions(result.map { it.second }, updates)
        if (result is ApiResult.Success) {
            connection = result.value.first
            nodes.values.toList().forEach(::loadNodeHierarchy)
            val pending = pendingSessionId ?: hiddenSession?.id?.also { pendingSessionId = it }
            val selection = selectedId
            // The root page validates its own rows; cached descendants need a targeted check, even while hidden.
            if (pending != null) loadSessionPath(pending, reveal = true)
            else if (selection != null && result.value.second.none { it.id == selection }) {
                loadSessionPath(selection, reveal = false)
            }
            val requestedAt = System.nanoTime()
            val activity = runInterruptible(Dispatchers.IO) { api.listActiveSessions(result.value.first) }
            if (project.isDisposed || readGeneration != generation) return
            activeSnapshot = when (activity) {
                is ApiResult.Success -> activity.value
                is ApiResult.Failure -> null
            }
            snapshotAt = requestedAt
            activityEvents.entries.removeIf { it.value.updatedAt < requestedAt }
            nodes.values.forEach { applyActivity(it.session) }
            sessions.repaint()
        }
        updateActions()
    }

    private fun clearActivity() {
        activeSnapshot = null
        activityEvents.clear()
        nodes.values.forEach {
            it.session.isRunning = null
            it.session.activityUpdatedAt = System.nanoTime()
        }
        sessions.repaint()
    }

    private fun applyActivity(session: SessionListItem) {
        val event = activityEvents[session.id]
        session.isRunning = event?.running ?: activeSnapshot?.contains(session.id)
        session.activityUpdatedAt = event?.updatedAt ?: snapshotAt
    }

    private fun loadNodeHierarchy(node: SessionNode) {
        probeChildren(node)
        if (node.session.id in expandedIds) loadChildren(node)
    }

    private fun probeChildren(node: SessionNode) {
        val current = connection ?: return
        if (node.existence != Existence.UNKNOWN) return
        val id = node.session.id
        val version = parentChanges[id]
        val readGeneration = generation
        node.existence = Existence.CHECKING
        hierarchyScope.launch {
            val result = hierarchyPermits.withPermit {
                runInterruptible(Dispatchers.IO) { api.hasChildSessions(current, id, allProjects) }
            }
            if (!isCurrent(node, readGeneration)) return@launch
            node.existence = when {
                node.childrenState == Children.LOADED -> if (node.childCount > 0) Existence.PRESENT else Existence.ABSENT
                version != parentChanges[id] -> Existence.PRESENT
                result is ApiResult.Success -> if (result.value) Existence.PRESENT else Existence.ABSENT
                else -> Existence.FAILED
            }
            model.nodeChanged(node)
        }
    }

    private fun loadChildren(node: SessionNode) {
        val current = connection ?: return
        if (node.childrenState == Children.LOADING || node.childrenState == Children.LOADED) return
        val id = node.session.id
        val version = parentChanges[id]
        val readGeneration = generation
        node.childrenState = Children.LOADING
        model.nodeChanged(node)
        hierarchyScope.launch {
            val updates = mutableMapOf<String, ListUpdate>()
            listUpdates.add(updates)
            val result = try {
                hierarchyPermits.withPermit {
                    runInterruptible(Dispatchers.IO) { api.listChildSessions(current, id, allProjects) }
                }
            } finally {
                listUpdates.removeAll { it === updates }
            }
            if (!isCurrent(node, readGeneration)) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val previousSelection = selectedSession
                    replaceChildren(node, reconciledRows(result.value, updates))
                    node.childrenState = if (version == parentChanges[id]) Children.LOADED else Children.NEEDS_LOAD
                    node.existence =
                        if (node.childCount > 0 || version != parentChanges[id]) Existence.PRESENT else Existence.ABSENT
                    pruneNodes()
                    if (selectedSession === previousSelection && (pendingSessionId == selectedId || pendingSessionId !in nodes)) rebuildTree()
                    else restoreSelection()
                    node.children().asSequence().filterIsInstance<SessionNode>().forEach(::loadNodeHierarchy)
                    if (node.childrenState == Children.NEEDS_LOAD && id in expandedIds) loadChildren(node)
                }

                is ApiResult.Failure -> {
                    node.childrenState = Children.FAILED
                    model.nodeChanged(node)
                }
            }
        }
    }

    private fun isCurrent(node: SessionNode, readGeneration: Long) =
        !project.isDisposed && scope.isActive && readGeneration == generation && nodes[node.session.id] === node

    private fun reconciledRows(rows: List<SessionListItem>, updates: Map<String, ListUpdate>) =
        rows.filterNot { updates[it.id] == ListUpdate.Deleted }.filter(::inScope).onEach { row ->
            (updates[row.id] as? ListUpdate.Renamed)?.let { row.title = it.title }
            applyActivity(row)
        }

    private fun replaceChildren(parent: DefaultMutableTreeNode, rows: List<SessionListItem>) {
        parent.removeAllChildren()
        rows.forEachIndexed { index, session ->
            val node = nodes.getOrPut(session.id) { SessionNode(session) }
            node.session = session
            node.listOrder = index.toLong()
            if ((parentChanges[session.id] ?: 0L) > invalidatedAtVersion) node.existence = Existence.PRESENT
            parent.add(node)
        }
    }

    private fun pruneNodes() {
        val attached =
            root.preorderEnumeration().asSequence().filterIsInstance<SessionNode>().map { it.session.id }.toSet()
        nodes.keys.retainAll(attached)
        expandedIds.retainAll(attached)
    }

    private fun restoreSelection() {
        val pending = pendingSessionId?.takeIf { it in nodes && it != selectedId }
        if (pending != null) cancelPendingSelection()
        selectSessionRow(pending ?: selectedId, reveal = pending != null)
    }

    private fun readSessionPath(service: OpenCodeConnection, sessionId: String): ApiResult<List<SessionListItem>> {
        val path = mutableListOf<SessionListItem>()
        var id: String? = sessionId
        while (id != null) {
            val session = when (val result = api.getSession(service, id)) {
                is ApiResult.Failure -> return result
                is ApiResult.Success -> result.value
            }
            path.add(session)
            id = session.parentID
        }
        return ApiResult.Success(path.asReversed())
    }

    private fun loadSessionPath(sessionId: String, reveal: Boolean) {
        if (revealJob?.isActive == true || connection == null && isBusy) return
        val readGeneration = generation
        val current = connection
        revealJob = hierarchyScope.launch {
            val updates = mutableMapOf<String, ListUpdate>()
            listUpdates.add(updates)
            val request = { service: OpenCodeConnection -> readSessionPath(service, sessionId) }
            val result = try {
                if (current == null) executeApiRequest("Unable to reveal session", request)
                else hierarchyPermits.withPermit { runInterruptible(Dispatchers.IO) { request(current) } }
            } finally {
                listUpdates.removeAll { it === updates }
            }
            if (project.isDisposed || readGeneration != generation) return@launch
            val expectedId = if (reveal) pendingSessionId else selectedId
            if (expectedId != sessionId) return@launch
            val path = when (result) {
                is ApiResult.Success -> result.value
                is ApiResult.Failure -> {
                    if ((result.error as? ApiError.HttpError)?.statusCode == 404 && sessionId in nodes) {
                        removeSessionRow(sessionId)
                    }
                    // An optimistic TUI route can precede creation; a later created event retries it.
                    return@launch
                }
            }
            // Reject the whole ancestry if an ancestor was deleted; filtering it alone would attach an orphan.
            if (path.any { updates[it.id] == ListUpdate.Deleted }) return@launch
            val target = path.last()
            if (!inScope(target)) {
                removeFilteredRow(sessionId)
                cancelPendingSelection()
                selectSessionRow(null)
                setHiddenSession(target)
                return@launch
            }
            var parent: DefaultMutableTreeNode = root
            reconciledRows(path, updates).forEach { session ->
                val node = nodes.getOrPut(session.id) { SessionNode(session) }
                node.session = session
                if (node.parent !== parent) {
                    node.listOrder = parent.children().asSequence().filterIsInstance<SessionNode>()
                        .maxOfOrNull { it.listOrder }?.plus(1) ?: 0
                    parent.add(node)
                }
                if (parent is SessionNode) parent.existence = Existence.PRESENT
                parent = node
            }
            pendingSessionId = null
            selectSessionRow(sessionId, reveal = reveal)
            path.mapNotNull { nodes[it.id] }.forEach(::loadNodeHierarchy)
        }
    }

    fun createSession() {
        mutateSession(Mutation.CREATE, api::createSession) { session ->
            cancelPendingSelection()
            val node = SessionNode(session)
            node.listOrder = root.children().asSequence().filterIsInstance<SessionNode>()
                .minOfOrNull { it.listOrder }?.minus(1) ?: 0
            nodes[session.id] = node
            root.insert(node, 0)
            selectSessionRow(session.id)
            onSessionChosen(session)
        }
    }

    fun renameSession(session: SessionListItem, newTitle: String) {
        // A modal dialog can outlive a refresh or ENV reset; only rename its original row.
        if (selectedSession !== session) return
        mutateSession(Mutation.RENAME, { api.renameSession(it, session.id, newTitle) })
    }

    fun deleteSession(session: SessionListItem) {
        if (selectedSession !== session) return
        mutateSession(Mutation.DELETE, { api.deleteSession(it, session.id) }) {
            removeSessionRow(session.id)
        }
    }

    private fun removeSessionRow(sessionId: String) {
        if (hiddenSession?.id == sessionId) setHiddenSession(null)
        val node = nodes[sessionId]
        val removed = node?.preorderEnumeration()?.asSequence()?.filterIsInstance<SessionNode>()
            ?.map { it.session.id }?.toSet().orEmpty() + sessionId
        listUpdates.forEach { updates -> removed.forEach { updates[it] = ListUpdate.Deleted } }
        if (pendingSessionId in removed) cancelPendingSelection()
        val parent = node?.parent as? SessionNode
        node?.removeFromParent()
        if (parent?.childrenState == Children.LOADED && parent.childCount == 0) parent.existence = Existence.ABSENT
        removed.forEach {
            nodes.remove(it)
            activityEvents.remove(it)
            parentChanges.remove(it)
        }
        expandedIds.removeAll(removed)
        if (node == null) return
        if (selectedId in removed) selectSessionRow(null) else rebuildTree()
        updateActions()
    }

    private fun removeFilteredRow(sessionId: String) {
        val node = nodes[sessionId] ?: return
        node.removeFromParent()
        pruneNodes()
        if (selectedId !in nodes) selectSessionRow(null) else rebuildTree()
    }

    private suspend fun <T> executeApiRequest(
        failureMessage: String,
        request: (OpenCodeConnection) -> ApiResult<T>,
    ): ApiResult<T> = try {
        runInterruptible(Dispatchers.IO) {
            readConnection().flatMap { connection ->
                connection?.let(request)
                    ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        ApiResult.Failure(ApiError.NetworkError(failureMessage))
    }

    private fun <T> mutateSession(
        operation: Mutation,
        request: (OpenCodeConnection) -> ApiResult<T>,
        onSuccess: (T) -> Unit = {},
    ) {
        if (project.isDisposed || isBusy || !scope.isActive) return
        mutation = operation
        requestJob = scope.launch {
            updateActions()
            try {
                val result = executeApiRequest("Unable to ${operation.verb} session", request)
                if (project.isDisposed) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        onSuccess(result.value)
                        invalidateHierarchy()
                        loadSessions()
                    }

                    is ApiResult.Failure -> {
                        val title = "Failed to ${operation.verb} session"
                        val message = when (val error = result.error) {
                            is ApiError.HttpError -> "$title (HTTP ${error.statusCode})."
                            is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                            is ApiError.ParseError -> "$title: invalid native response."
                        }
                        project.showNotification(title, message, NotificationType.ERROR)
                    }
                }
            } finally {
                updateActions()
            }
        }
    }

    private fun showSessions(result: ApiResult<List<SessionListItem>>, updates: Map<String, ListUpdate>) {
        when (result) {
            is ApiResult.Success -> {
                val rows = reconciledRows(result.value, updates)
                val activeRoot = nodes[selectedId]?.path?.filterIsInstance<SessionNode>()?.firstOrNull()?.session?.id
                // Keep only the active ancestry outside the newest 50 roots; loadSessions validates the selected path.
                val extraRoot = nodes[activeRoot]?.session?.takeIf { session ->
                    inScope(session) && rows.none { it.id == session.id }
                }
                replaceChildren(root, rows + listOfNotNull(extraRoot))
                pruneNodes()
                restoreSelection()
            }

            is ApiResult.Failure -> {
                val message = when (val error = result.error) {
                    is ApiError.HttpError -> "Sessions refresh failed (HTTP ${error.statusCode})."
                    is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                    is ApiError.ParseError -> "Sessions refresh failed: invalid native response."
                }
                project.showNotification(
                    "Failed to refresh sessions",
                    if (root.childCount == 0) message else "$message Showing stale results.",
                    NotificationType.ERROR,
                )
            }
        }
    }

    override fun dispose() {
        cancelPendingSelection()
        scope.cancel()
        selectSessionRow(null)
    }
}

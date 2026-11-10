package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.AutoRenameSessionAction
import com.ashotn.opencode.relay.actions.ClearSelectedSessionAction
import com.ashotn.opencode.relay.actions.DeleteSessionAction
import com.ashotn.opencode.relay.actions.NewSessionAction
import com.ashotn.opencode.relay.actions.RenameSessionAction
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.core.session.PendingSessionSelection
import com.ashotn.opencode.relay.util.getStringOrNull
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListUiUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class SessionsPanel(
    private val project: Project,
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val model = DefaultListModel<SessionListItem>()
    private val sessions = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 5
        emptyText.text = "No sessions for this directory"
        putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                putClientProperty("html.disable", true)
                val session = value as? SessionListItem
                text = session?.displayTitle.orEmpty()
                toolTipText = session?.id
                icon = if (session?.isRunning == true) AnimatedIcon.Default.INSTANCE else EmptyIcon.ICON_16
                if (!isSelected && session?.isRunning == true) {
                    foreground = JBColor(Color(0x1565C0), Color(0x90CAF9))
                }
                getAccessibleContext().apply {
                    accessibleName = text
                    accessibleDescription = when (session?.isRunning) {
                        true -> "Running"
                        false -> "Inactive"
                        null -> "Activity unavailable"
                    }
                }
                font = font.deriveFont(java.awt.Font.BOLD)
                border = JBUI.Borders.empty(4, 8)
                return this
            }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var requestJob: Job? = null
    private val pendingSelection = PendingSessionSelection()
    private var eventJob: Job? = null
    private sealed interface ListUpdate {
        data class Renamed(val title: String) : ListUpdate
        data object Deleted : ListUpdate
    }

    // Events received during a list read override its older rows.
    private var listUpdates: MutableMap<String, ListUpdate>? = null

    private enum class Mutation(val verb: String) { CREATE("create"), RENAME("rename"), DELETE("delete") }

    private var mutation: Mutation? = null
    var onSelectionChanged: (SessionListItem?) -> Unit = {}
    var onSessionChosen: (SessionListItem?) -> Unit = {}
    private var replacingRows = false
    val selectedSession: SessionListItem? get() = sessions.selectedValue
    val isBusy: Boolean get() = requestJob?.isActive == true
    val isCreating: Boolean get() = isBusy && mutation == Mutation.CREATE
    val isRenaming: Boolean get() = isBusy && mutation == Mutation.RENAME
    val isDeleting: Boolean get() = isBusy && mutation == Mutation.DELETE

    private val refreshAction = object : DumbAwareAction("Refresh", "Refresh sessions", AllIcons.Actions.Refresh) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = !isBusy && scope.isActive
        }

        override fun actionPerformed(e: AnActionEvent) = refresh()
    }
    private val api = SessionApiClient()
    private var initialLoadAttempted = false
    private val toolbar: ActionToolbar

    init {
        val newSession = ActionManager.getInstance().getAction(NewSessionAction::class.java.name)
        newSession.registerCustomShortcutSet(this, this)
        val clearSelection = ActionManager.getInstance().getAction(ClearSelectedSessionAction::class.java.name)
        clearSelection.registerCustomShortcutSet(this, this)
        val renameSession = ActionManager.getInstance().getAction(RenameSessionAction::class.java.name)
        renameSession.registerCustomShortcutSet(this, this)
        val deleteSession = ActionManager.getInstance().getAction(DeleteSessionAction::class.java.name)
        deleteSession.registerCustomShortcutSet(this, this)
        val autoRename = ActionManager.getInstance().getAction(AutoRenameSessionAction::class.java.name)
        val actions = DefaultActionGroup().apply {
            add(newSession)
            add(clearSelection)
            add(renameSession)
            add(deleteSession)
            add(refreshAction)
        }
        toolbar =
            ActionManager.getInstance().createActionToolbar("OpenCode.SessionListHeader", actions, true).apply {
                targetComponent = sessions
            }
        sessions.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                toolbar.updateActionsAsync()
                if (!replacingRows) {
                    cancelPendingSelection()
                    onSelectionChanged(selectedSession)
                    onSessionChosen(selectedSession)
                }
            }
        }
        ListUiUtil.Selection.installSelectionOnRightClick(sessions)
        PopupHandler.installPopupMenu(
            sessions,
            DefaultActionGroup(renameSession, autoRename, deleteSession),
            ActionPlaces.POPUP
        )
        border = JBUI.Borders.emptyRight(4)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JBLabel("Sessions").apply {
                font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                foreground = JBUI.CurrentTheme.Label.disabledForeground()
                border = JBUI.Borders.empty(4, 8, 2, 4)
            }, BorderLayout.WEST)
            add(toolbar.component, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(JBScrollPane(sessions), BorderLayout.CENTER)
        minimumSize = JBUI.size(200, 60)
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[ClearSelectedSessionAction.SESSION_LIST] = sessions
        sink[RenameSessionAction.SESSIONS_PANEL] = this
    }

    fun setAreaVisible(visible: Boolean) {
        if (!visible) return
        if (eventJob == null) eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) subscription@ {
            events.collect { event ->
                if (event.type == "server.connected" ||
                    event.type == "session.created" && event.directory == project.basePath
                ) {
                    if (event.type == "server.connected") {
                        clearActivity()
                    }
                    val pendingRequest = requestJob
                    this@subscription.launch {
                        pendingRequest?.join()
                        refresh()
                    }
                } else if (event.directory == null || event.directory == project.basePath) {
                    val id = event.data.getStringOrNull("sessionID") ?: return@collect
                    if (event.type == "session.renamed") {
                        val title = event.data.getStringOrNull("title") ?: return@collect
                        listUpdates?.let { updates ->
                            if (updates[id] != ListUpdate.Deleted) updates[id] = ListUpdate.Renamed(title)
                        }
                        model.elements().asSequence().firstOrNull { it.id == id }?.title = title
                        sessions.repaint()
                        return@collect
                    }
                    if (event.type == "session.deleted") {
                        listUpdates?.set(id, ListUpdate.Deleted)
                        removeSessionRow(id)
                        return@collect
                    }
                    val running = when (event.type) {
                        "session.execution.started" -> true
                        "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> false
                        else -> return@collect
                    }
                    model.elements().asSequence().firstOrNull { it.id == id }?.apply {
                        isRunning = running
                        activityUpdatedAt = System.nanoTime()
                    }
                    sessions.repaint()
                }
            }
        }
        if (!initialLoadAttempted) refresh()
    }

    fun reset() {
        requestJob?.cancel()
        eventJob?.cancel()
        eventJob = null
        cancelPendingSelection()
        initialLoadAttempted = false
        listUpdates = null
        selectSessionRow(null)
        model.clear()
    }

    fun cancelPendingSelection() {
        pendingSelection.clear()
    }

    fun handleTuiSessionChanged(sessionId: String?) {
        if (!scope.isActive || project.isDisposed) return
        val deferred = pendingSelection.shouldDeferSelection(sessionId) { id ->
            (0 until model.size()).any { model[it].id == id }
        }
        if (selectedSession?.id == sessionId) return
        selectSessionRow(if (deferred) null else sessionId)
    }

    private fun selectSessionRow(sessionId: String?) {
        replacingRows = true
        try {
            val index = (0 until model.size()).firstOrNull { model[it].id == sessionId }
            if (index == null) sessions.clearSelection() else sessions.selectedIndex = index
        } finally {
            replacingRows = false
        }
        onSelectionChanged(selectedSession)
    }

    private fun refresh() {
        if (!scope.isActive || project.isDisposed || isBusy) return
        val initialLoad = !initialLoadAttempted
        initialLoadAttempted = true
        mutation = null
        requestJob = scope.launch {
            toolbar.updateActionsAsync()
            loadSessions(initialLoad)
        }
    }

    private suspend fun loadSessions(initialLoad: Boolean = false) {
        val updates = mutableMapOf<String, ListUpdate>()
        listUpdates = updates
        val result = try {
            executeApiRequest("Unable to read project sessions") { connection ->
                api.listSessions(connection).map { connection to it }
            }
        } finally {
            if (listUpdates === updates) listUpdates = null
        }
        if (project.isDisposed) return
        if (result is ApiResult.Failure) clearActivity()
        // Native may still be starting; server.connected will trigger the next read.
        val waitingForService = initialLoad && result is ApiResult.Failure && result.error is ApiError.NetworkError
        if (!waitingForService) showSessions(result.map { it.second }, updates)
        if (result is ApiResult.Success) {
            val requestedAt = System.nanoTime()
            val activity = runInterruptible(Dispatchers.IO) { api.listActiveSessions(result.value.first) }
            if (activity is ApiResult.Success) {
                model.elements().asSequence().forEach {
                    if (it.activityUpdatedAt < requestedAt) {
                        it.isRunning = it.id in activity.value
                        it.activityUpdatedAt = requestedAt
                    }
                }
                sessions.repaint()
            }
        }
        toolbar.updateActionsAsync()
    }

    private fun clearActivity() {
        model.elements().asSequence().forEach {
            it.isRunning = null
            it.activityUpdatedAt = System.nanoTime()
        }
        sessions.repaint()
    }

    fun createSession() {
        mutateSession(Mutation.CREATE, api::createSession) { session ->
            cancelPendingSelection()
            replacingRows = true
            try {
                model.add(0, session)
                sessions.selectedIndex = 0
            } finally {
                replacingRows = false
            }
            onSelectionChanged(session)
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
        pendingSelection.consumeIfResolved(setOf(sessionId))
        val index = (0 until model.size()).firstOrNull { model[it].id == sessionId } ?: return
        val wasSelected = selectedSession?.id == sessionId
        replacingRows = true
        try {
            if (wasSelected) sessions.clearSelection()
            model.remove(index)
        } finally {
            replacingRows = false
        }
        if (wasSelected) onSelectionChanged(null)
        toolbar.updateActionsAsync()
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
            toolbar.updateActionsAsync()
            try {
                val result = executeApiRequest("Unable to ${operation.verb} session", request)
                if (project.isDisposed) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        onSuccess(result.value)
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
                toolbar.updateActionsAsync()
            }
        }
    }

    private fun showSessions(result: ApiResult<List<SessionListItem>>, updates: Map<String, ListUpdate>) {
        when (result) {
            is ApiResult.Success -> {
                val rows = result.value.filterNot { updates[it.id] == ListUpdate.Deleted }
                rows.forEach { row ->
                    val update = updates[row.id]
                    if (update is ListUpdate.Renamed) row.title = update.title
                }
                val selectedId = pendingSelection.consumeIfResolved(rows.map { it.id }.toSet())
                    ?: selectedSession?.id
                replacingRows = true
                try {
                    model.clear()
                    model.addAll(rows)
                } finally {
                    replacingRows = false
                }
                selectSessionRow(selectedId)
            }

            is ApiResult.Failure -> {
                val message = when (val error = result.error) {
                    is ApiError.HttpError -> "Sessions refresh failed (HTTP ${error.statusCode})."
                    is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                    is ApiError.ParseError -> "Sessions refresh failed: invalid native response."
                }
                project.showNotification(
                    "Failed to refresh sessions",
                    if (model.isEmpty) message else "$message Showing stale results.",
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

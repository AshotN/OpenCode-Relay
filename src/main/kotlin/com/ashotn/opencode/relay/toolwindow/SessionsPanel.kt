package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.AutoRenameSessionAction
import com.ashotn.opencode.relay.actions.ClearSelectedSessionAction
import com.ashotn.opencode.relay.actions.DeleteSessionAction
import com.ashotn.opencode.relay.actions.NewSessionAction
import com.ashotn.opencode.relay.actions.RenameSessionAction
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListUiUtil
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class SessionsPanel(
    private val project: Project,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val model = DefaultListModel<SessionListItem>()
    private val sessions = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 5
        emptyText.text = "No sessions for this directory"
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                putClientProperty("html.disable", true)
                val session = value as? SessionListItem
                text = session?.displayTitle.orEmpty()
                toolTipText = session?.id
                font = font.deriveFont(java.awt.Font.BOLD)
                border = JBUI.Borders.empty(4, 8)
                return this
            }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var requestJob: Job? = null
    private enum class Mutation { CREATE, RENAME, DELETE }
    private var mutation: Mutation? = null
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
            if (!it.valueIsAdjusting) toolbar.updateActionsAsync()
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
        if (visible && !initialLoadAttempted) refresh()
    }

    fun reset() {
        requestJob?.cancel()
        initialLoadAttempted = false
        model.clear()
    }

    private fun refresh() {
        if (!scope.isActive || project.isDisposed || isBusy) return
        initialLoadAttempted = true
        mutation = null
        requestJob = scope.launch {
            toolbar.updateActionsAsync()
            loadSessions()
        }
    }

    private suspend fun loadSessions() {
        val result = try {
            runInterruptible(Dispatchers.IO) {
                readConnection().flatMap { connection ->
                    connection?.let(api::listSessions)
                        ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ApiResult.Failure(ApiError.NetworkError("Unable to read project sessions"))
        }
        if (project.isDisposed) return
        showSessions(result)
        toolbar.updateActionsAsync()
    }

    fun createSession() {
        if (project.isDisposed || isBusy || !scope.isActive) return
        mutation = Mutation.CREATE
        requestJob = scope.launch {
            toolbar.updateActionsAsync()
            try {
                val result = try {
                    runInterruptible(Dispatchers.IO) {
                        readConnection().flatMap { connection ->
                            connection?.let(api::createSession)
                                ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ApiResult.Failure(ApiError.NetworkError("Unable to create session"))
                }
                if (project.isDisposed) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        model.add(0, result.value)
                        sessions.selectedIndex = 0
                        project.showNotification(
                            "New session created",
                            "Created ${result.value.id}. Selected in Sessions only; the TUI has not switched. " +
                                    "In the native TUI, use Open session or project (default Ctrl+O) and paste this ID.",
                            NotificationType.INFORMATION,
                        )
                        loadSessions()
                    }

                    is ApiResult.Failure -> {
                        val message = when (val error = result.error) {
                            is ApiError.HttpError -> "Failed to create session (HTTP ${error.statusCode})."
                            is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                            is ApiError.ParseError -> "Failed to create session: invalid native response."
                        }
                        project.showNotification("Failed to create session", message, NotificationType.ERROR)
                    }
                }
            } finally {
                toolbar.updateActionsAsync()
            }
        }
    }

    fun renameSession(session: SessionListItem, newTitle: String) {
        if (project.isDisposed) return
        // A modal dialog can outlive a refresh or ENV reset; only rename its original row.
        if (isBusy || selectedSession !== session) return
        mutation = Mutation.RENAME
        requestJob = scope.launch {
            toolbar.updateActionsAsync()
            try {
                val result = try {
                    runInterruptible(Dispatchers.IO) {
                        readConnection().flatMap { connection ->
                            connection?.let { api.renameSession(it, session.id, newTitle) }
                                ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ApiResult.Failure(ApiError.NetworkError("Unable to rename session"))
                }
                if (project.isDisposed) return@launch
                when (result) {
                    is ApiResult.Success -> loadSessions()

                    is ApiResult.Failure -> {
                        val message = when (val error = result.error) {
                            is ApiError.HttpError -> "Failed to rename session (HTTP ${error.statusCode})."
                            is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                            is ApiError.ParseError -> "Failed to rename session: invalid native response."
                        }
                        project.showNotification("Failed to rename session", message, NotificationType.ERROR)
                    }
                }
            } finally {
                toolbar.updateActionsAsync()
            }
        }
    }

    fun deleteSession(session: SessionListItem) {
        if (project.isDisposed || isBusy || selectedSession !== session) return
        mutation = Mutation.DELETE
        requestJob = scope.launch {
            toolbar.updateActionsAsync()
            try {
                val result = try {
                    runInterruptible(Dispatchers.IO) {
                        readConnection().flatMap { connection ->
                            connection?.let { api.deleteSession(it, session.id) }
                                ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ApiResult.Failure(ApiError.NetworkError("Unable to delete session"))
                }
                if (project.isDisposed) return@launch
                when (result) {
                    is ApiResult.Success -> {
                        model.removeElement(session)
                        loadSessions()
                    }

                    is ApiResult.Failure -> {
                        val message = when (val error = result.error) {
                            is ApiError.HttpError -> "Failed to delete session (HTTP ${error.statusCode})."
                            is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                            is ApiError.ParseError -> "Failed to delete session: invalid native response."
                        }
                        project.showNotification("Failed to delete session", message, NotificationType.ERROR)
                    }
                }
            } finally {
                toolbar.updateActionsAsync()
            }
        }
    }

    private fun showSessions(result: ApiResult<List<SessionListItem>>) {
        when (result) {
            is ApiResult.Success -> {
                val selectedId = sessions.selectedValue?.id
                model.clear()
                model.addAll(result.value)
                sessions.selectedIndex = result.value.indexOfFirst { it.id == selectedId }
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
        scope.cancel()
        sessions.clearSelection()
    }
}

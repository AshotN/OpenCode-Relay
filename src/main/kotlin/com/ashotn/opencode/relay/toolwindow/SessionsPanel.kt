package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.ActionStrings
import com.ashotn.opencode.relay.actions.ClearSelectedSessionAction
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
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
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
import javax.swing.Icon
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
                text = session?.title?.takeIf { it.isNotBlank() } ?: session?.id.orEmpty()
                toolTipText = session?.id
                font = font.deriveFont(java.awt.Font.BOLD)
                border = JBUI.Borders.empty(4, 8)
                return this
            }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var refreshJob: Job? = null
    private val refreshAction = object : DumbAwareAction("Refresh", "Refresh sessions", AllIcons.Actions.Refresh) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = refreshJob?.isActive != true && scope.isActive && !project.isDisposed
        }

        override fun actionPerformed(e: AnActionEvent) = refresh()
    }
    private val api = SessionApiClient()
    private var directory = project.basePath
    private var attempted = false
    private var areaVisible = false

    init {
        val clearSelection = checkNotNull(ActionManager.getInstance().getAction(ClearSelectedSessionAction::class.java.name))
        clearSelection.registerCustomShortcutSet(this, this)
        val actions = DefaultActionGroup().apply {
            add(unavailableAction(ActionStrings.NEW_SESSION, AllIcons.General.Add))
            add(clearSelection)
            add(unavailableAction(ActionStrings.RENAME_SESSION, AllIcons.Actions.InlayRenameInNoCodeFiles))
            add(unavailableAction(ActionStrings.DELETE_SESSION, AllIcons.Actions.GC))
            add(refreshAction)
        }
        val toolbar =
            ActionManager.getInstance().createActionToolbar("OpenCode.SessionListHeader", actions, true).apply {
                targetComponent = sessions
            }
        sessions.addListSelectionListener {
            if (!it.valueIsAdjusting) toolbar.updateActionsAsync()
        }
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
    }

    private fun unavailableAction(strings: ActionStrings, icon: Icon) =
        object : DumbAwareAction(strings.text, "Awaiting V2 support", icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = false
            }

            override fun actionPerformed(e: AnActionEvent) = Unit
        }

    fun setAreaVisible(visible: Boolean) {
        areaVisible = visible
        if (visible && !attempted) refresh()
    }

    fun reset() {
        refreshJob?.cancel()
        attempted = false
        directory = project.basePath
        model.clear()
    }

    private fun refresh() {
        if (!scope.isActive || project.isDisposed || refreshJob?.isActive == true) return
        val requestDirectory = project.basePath
        if (directory != requestDirectory) reset()
        attempted = true
        refreshJob = scope.launch {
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
            if (project.isDisposed) return@launch
            if (requestDirectory != project.basePath) {
                reset()
                setAreaVisible(areaVisible)
                return@launch
            }
            showSessions(result)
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
    }
}

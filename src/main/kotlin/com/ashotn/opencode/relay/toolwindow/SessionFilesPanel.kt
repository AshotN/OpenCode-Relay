package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionChangeScope
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.util.showNotification
import com.ashotn.opencode.relay.util.getStringOrNull
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.SimpleDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.event.MouseEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class SessionFilesPanel(
    private val project: Project,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
) : JPanel(BorderLayout()), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val api = SessionApiClient()
    private var requestJob: Job? = null
    private var eventJob: Job? = null
    private var session: SessionListItem? = null

    private val scopeSelector = ComboBox(arrayOf("Whole session", "Latest turn"))
    private val changeScope: SessionChangeScope
        get() = if (scopeSelector.selectedIndex == 0) SessionChangeScope.WHOLE_SESSION else SessionChangeScope.LATEST_TURN

    private val model = DefaultListModel<SessionFileChange>()
    private val unavailableChanges = mutableSetOf<SessionFileChange>()

    private val files = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 5
        emptyText.text = "Select a session"

        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                putClientProperty("html.disable", true)

                val change = value as? SessionFileChange
                text = change?.let { "${it.file.substringAfterLast('/')}  +${it.additions} −${it.deletions}" }.orEmpty()
                toolTipText = change?.let {
                    "${it.file} (${it.status.name.lowercase()})" +
                            if (it in unavailableChanges) " — Historical text unavailable" else ""
                }
                isEnabled = change !in unavailableChanges
                border = JBUI.Borders.empty(4, 8)

                return this
            }
        }
    }

    private val refreshAction =
        object : DumbAwareAction("Refresh", "Refresh recorded changes", AllIcons.Actions.Refresh) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = session != null && scope.isActive && requestJob?.isActive != true
            }

            override fun actionPerformed(e: AnActionEvent) {
                if (requestJob?.isActive != true) refresh()
            }
        }

    private val toolbar = ActionManager.getInstance()
        .createActionToolbar("OpenCode.FilesHeader", DefaultActionGroup(refreshAction), true).apply {
            targetComponent = files
        }

    init {
        scopeSelector.accessibleContext.accessibleName = "Recorded changes scope"
        scopeSelector.addActionListener { refresh() }

        add(
            JPanel(BorderLayout()).apply {
                add(
                    JPanel(BorderLayout()).apply {
                        add(
                            JBLabel("Files").apply {
                                font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                                foreground = JBUI.CurrentTheme.Label.disabledForeground()
                                border = JBUI.Borders.empty(4, 8, 2, 4)
                            },
                            BorderLayout.WEST,
                        )
                        add(toolbar.component, BorderLayout.EAST)
                    },
                    BorderLayout.NORTH,
                )
                add(scopeSelector, BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(files), BorderLayout.CENTER)

        minimumSize = JBUI.size(140, 60)
        preferredSize = JBUI.size(220, 160)

        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                val index = files.locationToIndex(event.point)
                if (index < 0 || files.getCellBounds(index, index)?.contains(event.point) != true) return false

                openSelectedDiff()
                return true
            }
        }.installOn(files)

        DumbAwareAction.create { openSelectedDiff() }
            .registerCustomShortcutSet(com.intellij.openapi.actionSystem.CommonShortcuts.ENTER, files, this)
    }

    fun selectSession(selected: SessionListItem?) {
        if (session?.id == selected?.id && session?.directory == selected?.directory) return

        session = selected
        if (selected == null) {
            eventJob?.cancel()
            eventJob = null
            requestJob?.cancel()
            refreshUI()
        } else if (eventJob == null && !project.isDisposed && scope.isActive) {
            startEventListener()
        } else {
            refresh()
        }
    }

    private fun startEventListener() {
        files.emptyText.text = "Loading recorded changes…"
        eventJob = scope.launch {
            events
                // Subscribe before the initial read so completion events cannot fall into a gap.
                .onSubscription { withContext(Dispatchers.EDT) { refresh() } }
                .filter(::isReviewRefresh)
                .flowOn(Dispatchers.Default)
                .collect { event ->
                    val current = session ?: return@collect
                    if (event.type == "server.connected") {
                        refresh()
                        return@collect
                    }

                    if (event.data.getStringOrNull("sessionID") != current.id) return@collect
                    if (event.directory != null && event.directory != current.directory) return@collect

                    refresh()
                }
        }
    }

    private fun isReviewRefresh(event: OpenCodeEvent): Boolean = when (event.type) {
        "server.connected", "session.execution.succeeded", "session.execution.failed" -> true
        // Native resumes the same turn after shutdown rather than recording an idle boundary.
        "session.execution.interrupted" -> event.data.getStringOrNull("reason") != "shutdown"
        else -> false
    }

    private fun refreshUI() {
        model.clear()
        unavailableChanges.clear()
        files.emptyText.text = if (session == null) "Select a session" else "Loading recorded changes…"
        toolbar.updateActionsAsync()
    }

    private fun refresh() {
        val selected = session ?: return
        requestJob?.cancel()
        refreshUI()

        if (project.isDisposed || !scope.isActive) {
            return
        }

        val selectedScope = changeScope
        requestJob = scope.launch {
            toolbar.updateActionsAsync()

            try {
                val result = runInterruptible(Dispatchers.IO) {
                    readConnection().flatMap { connection ->
                        if (connection == null) ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                        else api.fetchSessionChanges(connection, selected.id, selectedScope)
                    }
                }

                if (project.isDisposed) return@launch

                when (result) {
                    is ApiResult.Success -> {
                        model.addAll(result.value)
                        files.emptyText.text = "No recorded changes"
                    }

                    is ApiResult.Failure -> {
                        files.emptyText.text = "Changes unavailable. Refresh to retry."
                        val message = when (val error = result.error) {
                            is ApiError.HttpError -> "Changes refresh failed (HTTP ${error.statusCode})."
                            is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                            is ApiError.ParseError -> "Changes refresh failed: invalid native response."
                        }

                        project.showNotification("Failed to refresh files", message, NotificationType.ERROR)
                    }
                }
            } finally {
                toolbar.updateActionsAsync()
            }
        }
    }

    private fun openSelectedDiff() {
        val selected = session ?: return
        val change = files.selectedValue ?: return
        if (change in unavailableChanges) return
        if (project.isDisposed || !scope.isActive || requestJob?.isActive == true) return

        val scopeLabel = scopeSelector.selectedItem as String
        requestJob = scope.launch {
            toolbar.updateActionsAsync()

            try {
                val diff = runInterruptible(Dispatchers.IO) { SessionChangeDiff.from(change) }
                if (project.isDisposed) return@launch

                if (diff == null) {
                    unavailableChanges.add(change)
                    files.repaint()
                    return@launch
                }

                val factory = DiffContentFactory.getInstance()
                val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.file.substringAfterLast('/'))
                val request = SimpleDiffRequest(
                    "${change.file} — $scopeLabel — ${selected.displayTitle} [${selected.id}]",
                    factory.create(project, diff.before, fileType),
                    factory.create(project, diff.after, fileType),
                    "Before — $scopeLabel",
                    "After — $scopeLabel",
                )

                DiffEditorTabFilesManager.getInstance(project)
                    .showDiffFile(SimpleDiffVirtualFile(request), true, true)
            } finally {
                toolbar.updateActionsAsync()
            }
        }
    }

    override fun dispose() {
        scope.cancel()
        model.clear()
    }
}

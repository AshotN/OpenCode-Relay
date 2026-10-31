package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionChangeScope
import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.ashotn.opencode.relay.api.session.SessionFileStatus
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.editor.SimpleDiffVirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListUiUtil
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseEvent
import java.awt.font.TextAttribute
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.border.CompoundBorder

internal class SessionFilesPanel(
    private val project: Project,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
) : BorderLayoutPanel(), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val api = SessionApiClient()
    private var requestJob: Job? = null
    private var session: SessionListItem? = null
    var onRefreshRequested: () -> Unit = ::refresh

    private val scopeSelector = ComboBox(arrayOf("Whole session", "Latest turn"))
    private val changeScope: SessionChangeScope
        get() = if (scopeSelector.selectedIndex == 0) SessionChangeScope.WHOLE_SESSION else SessionChangeScope.LATEST_TURN

    private val model = DefaultListModel<SessionFileChange>()
    private val unavailableChanges = mutableSetOf<SessionFileChange>()

    private val files = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        visibleRowCount = 5
        emptyText.text = "Select a session"
        cellRenderer = SessionFileRenderer(unavailableChanges)
    }

    private val refreshAction =
        object : DumbAwareAction("Refresh", "Refresh recorded changes", AllIcons.Actions.Refresh) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = session != null && scope.isActive && requestJob?.isActive != true
            }

            override fun actionPerformed(e: AnActionEvent) {
                if (requestJob?.isActive != true) onRefreshRequested()
            }
        }

    private val jumpToSourceAction = object : DumbAwareAction("Jump to Source", null, AllIcons.Actions.EditSource) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedSource() != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val file = selectedSource() ?: return
            OpenFileDescriptor(project, file).navigate(true)
        }
    }

    private val openDiffAction = object : DumbAwareAction("Open Diff", null, AllIcons.Actions.Diff) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = files.selectedValue?.let { it !in unavailableChanges } == true &&
                    scope.isActive && requestJob?.isActive != true
        }

        override fun actionPerformed(e: AnActionEvent) = openSelectedDiff()
    }

    private val toolbar = ActionManager.getInstance()
        .createActionToolbar(
            "OpenCode.FilesHeader", DefaultActionGroup(jumpToSourceAction, openDiffAction, refreshAction), true,
        ).apply {
            targetComponent = files
        }

    init {
        scopeSelector.accessibleContext.accessibleName = "Recorded changes scope"
        scopeSelector.addActionListener { refresh() }

        val title = JBLabel("Files").apply {
            font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
            foreground = JBUI.CurrentTheme.Label.disabledForeground()
            border = JBUI.Borders.empty(4, 8, 2, 4)
        }
        val header = BorderLayoutPanel().addToLeft(title).addToRight(toolbar.component)
        addToTop(BorderLayoutPanel().addToTop(header).addToCenter(scopeSelector))
        addToCenter(JBScrollPane(files))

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

        files.addListSelectionListener { toolbar.updateActionsAsync() }
        ListUiUtil.Selection.installSelectionOnRightClick(files)
        PopupHandler.installPopupMenu(
            files, DefaultActionGroup(jumpToSourceAction, openDiffAction), ActionPlaces.POPUP,
        )
        jumpToSourceAction.registerCustomShortcutSet(CommonShortcuts.getEditSource(), files, this)
        openDiffAction.registerCustomShortcutSet(CommonShortcuts.ENTER, files, this)
    }

    fun selectSession(selected: SessionListItem?) {
        if (session?.id == selected?.id && session?.directory == selected?.directory) return

        session = selected
        requestJob?.cancel()
        refreshUI()
    }

    suspend fun awaitRefresh() {
        requestJob?.join()
    }

    private fun refreshUI() {
        model.clear()
        unavailableChanges.clear()
        files.emptyText.text = if (session == null) "Select a session" else "Loading recorded changes…"
        toolbar.updateActionsAsync()
    }

    fun refresh() {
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

    private fun selectedSource(): VirtualFile? {
        val selected = session ?: return null
        val change = files.selectedValue ?: return null
        if (change.status == SessionFileStatus.DELETED) return null

        val directory = LocalFileSystem.getInstance().findFileByPath(selected.directory) ?: return null
        // Native patch paths are relative to the nearest Git root, not the session directory.
        val root = generateSequence(directory) { it.parent }.firstOrNull { it.findChild(".git") != null } ?: return null

        val relative = try {
            Path.of(change.file)
        } catch (_: InvalidPathException) {
            return null
        }

        val path = root.toNioPath().resolve(relative).normalize()
        if (relative.isAbsolute || !path.startsWith(root.toNioPath())) return null

        return LocalFileSystem.getInstance().findFileByNioFile(path)?.takeUnless { it.isDirectory }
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

private class SessionFileRenderer(private val unavailableChanges: Set<SessionFileChange>) :
    JPanel(FlowLayout(FlowLayout.LEFT, 0, 0).apply { alignOnBaseline = true }), ListCellRenderer<SessionFileChange> {

    private val nameLabel = DefaultListCellRenderer().apply {
        putClientProperty("html.disable", true)
        isOpaque = false
    }
    private val countsLabel = JBLabel()

    init {
        add(nameLabel)
        add(countsLabel)
    }

    override fun getListCellRendererComponent(
        list: JList<out SessionFileChange>,
        value: SessionFileChange?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ): Component {
        nameLabel.getListCellRendererComponent(
            list, value?.file?.substringAfterLast('/').orEmpty(), index, selected, hasFocus,
        )
        background = nameLabel.background
        border = CompoundBorder(JBUI.Borders.empty(4, 8), nameLabel.border)
        nameLabel.border = JBUI.Borders.empty()
        isEnabled = value !in unavailableChanges
        nameLabel.isEnabled = isEnabled
        countsLabel.isEnabled = isEnabled
        toolTipText = value?.let {
            "${it.file} (${it.status.name.lowercase()})" +
                    if (it in unavailableChanges) " — Historical text unavailable" else ""
        }
        val nameFont = list.font.deriveFont(if (value?.status == SessionFileStatus.ADDED) Font.PLAIN else Font.BOLD)
        nameLabel.font = if (value?.status == SessionFileStatus.DELETED) {
            nameFont.deriveFont(mapOf(TextAttribute.STRIKETHROUGH to TextAttribute.STRIKETHROUGH_ON))
        } else nameFont
        if (!selected) nameLabel.foreground = when (value?.status) {
            SessionFileStatus.ADDED -> JBColor(0x2E7D32, 0x66BB6A)
            SessionFileStatus.DELETED -> JBColor.RED
            else -> list.foreground
        }
        countsLabel.text = value?.let { "  +${it.additions} −${it.deletions}" }.orEmpty()
        countsLabel.font = list.font
        countsLabel.foreground = if (selected) list.selectionForeground else list.foreground
        return this
    }
}

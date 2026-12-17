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
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.toolwindow.SessionTreeController.Children
import com.ashotn.opencode.relay.toolwindow.SessionTreeController.Existence
import com.ashotn.opencode.relay.toolwindow.SessionTreeController.SessionNode
import com.ashotn.opencode.relay.tui.NativeSessionPins
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.RowIcon
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import java.awt.BorderLayout
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JButton
import javax.swing.JTree
import javax.swing.SwingUtilities

internal class SessionsPanel(
    project: Project,
    events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
    pins: Flow<Set<String>> = project.service<NativeSessionPins>().pins,
    readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
) : JPanel(BorderLayout()), Disposable, UiDataProvider {
    private val controller = SessionTreeController(project, events, pins, readConnection, ::updateActions)
    private val toolbar: ActionToolbar
    private val sessionFilter = ComboBox(arrayOf("Current project", "All projects"))
    private val hiddenMessage = JBLabel()
    private val showAll = JButton("Show all projects").apply {
        addActionListener { sessionFilter.selectedIndex = 1 }
    }
    private val hiddenNotice = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isVisible = false
        border = JBUI.Borders.empty(4, 8)
        add(hiddenMessage, BorderLayout.CENTER)
        add(showAll, BorderLayout.EAST)
    }

    var onSelectionChanged: (SessionListItem?) -> Unit
        get() = controller.onSelectionChanged
        set(value) {
            controller.onSelectionChanged = value
        }
    var onSessionChosen: (SessionListItem?) -> Unit
        get() = controller.onSessionChosen
        set(value) {
            controller.onSessionChosen = value
        }
    val selectedSession: SessionListItem? get() = controller.selectedSession
    val isBusy: Boolean get() = controller.isBusy
    val isCreating: Boolean get() = controller.isCreating
    val isRenaming: Boolean get() = controller.isRenaming
    val isDeleting: Boolean get() = controller.isDeleting

    private val refreshAction = object : DumbAwareAction("Refresh", "Refresh sessions", AllIcons.Actions.Refresh) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = !isBusy && controller.isActive
        }

        override fun actionPerformed(e: AnActionEvent) = controller.refresh()
    }

    init {
        val sessions = controller.sessions
        sessionFilter.accessibleContext.accessibleName = "Session filter"
        sessionFilter.addActionListener { controller.setAllProjects(sessionFilter.selectedIndex == 1) }
        controller.onHiddenSessionChanged = { session ->
            hiddenNotice.isVisible = session != null && !controller.allProjects
            hiddenMessage.text = session?.let {
                "<html>This session is in ${StringUtil.escapeXmlEntities(it.directory)}.<br>" +
                        "It is hidden by “Current project.”</html>"
            }
            hiddenNotice.revalidate()
            hiddenNotice.repaint()
        }
        sessions.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean,
                row: Int, hasFocus: Boolean,
            ) {
                val node = value as? SessionNode
                val session = node?.session
                val pinned = session != null && session.id in controller.pinnedIds
                val pinDescription = if (pinned) "Pinned" else null
                val childAgent = if (session?.parentID != null) {
                    session.agent?.takeIf { it.isNotBlank() } ?: "unknown"
                } else null
                val agentDescription = childAgent?.let { "Agent: $it" }
                val agentIcon = when (childAgent) {
                    null -> null
                    "explore" -> AllIcons.Actions.Find
                    "general" -> AllIcons.General.User
                    else -> AllIcons.Nodes.Plugin
                }
                val status = when {
                    node?.childrenState == Children.LOADING -> " (loading children…)"
                    node?.childrenState == Children.FAILED || node?.existence == Existence.FAILED ->
                        " (children unavailable; Refresh to retry)"

                    else -> ""
                }
                val text = session?.displayTitle.orEmpty() + status
                val attributes = when {
                    session?.isRunning == true && (!selected || !tree.hasFocus()) ->
                        SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(Color(0x1565C0), Color(0x90CAF9)))
                    pinned && !selected ->
                        SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(Color(0x806000), Color(0xD4B768)))
                    else -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                }
                append(text, attributes)
                toolTipText = listOfNotNull(
                    session?.id, session?.directory?.takeIf { controller.allProjects }, pinDescription, agentDescription,
                ).joinToString(" — ") + status
                val activityIcon = if (session?.isRunning == true) AnimatedIcon.Default.INSTANCE else EmptyIcon.ICON_16
                // Reserve the activity slot so live status changes do not change cached tree row widths.
                icon = if (agentIcon != null) RowIcon(agentIcon, activityIcon) else activityIcon
                if (pinned) icon = RowIcon(icon, AllIcons.Nodes.Favorite)
                getAccessibleContext().apply {
                    accessibleName = text
                    val activity = when (session?.isRunning) {
                        true -> "Running"
                        false -> "Inactive"
                        null -> "Activity unavailable"
                    }
                    accessibleDescription = listOfNotNull(activity, pinDescription, agentDescription).joinToString("; ")
                }
                border = JBUI.Borders.empty(4, 2)
            }
        }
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
        sessions.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(event: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(event)) {
                    sessions.getPathForLocation(event.x, event.y)?.let { sessions.selectionPath = it }
                }
            }
        })
        PopupHandler.installPopupMenu(
            sessions,
            DefaultActionGroup(renameSession, autoRename, deleteSession),
            ActionPlaces.POPUP
        )
        border = JBUI.Borders.emptyRight(4)
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JBLabel("Sessions").apply {
                font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
                foreground = JBUI.CurrentTheme.Label.disabledForeground()
                border = JBUI.Borders.empty(4, 8, 2, 4)
            }, BorderLayout.WEST)
            add(toolbar.component, BorderLayout.EAST)
        }
        add(JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(header, BorderLayout.NORTH)
                add(sessionFilter, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(hiddenNotice, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(JBScrollPane(sessions), BorderLayout.CENTER)
        minimumSize = JBUI.size(200, 60)
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[RenameSessionAction.SESSIONS_PANEL] = this
    }

    private fun updateActions() {
        toolbar.updateActionsAsync()
        val canChangeFilter = !isCreating && !isRenaming && !isDeleting
        sessionFilter.isEnabled = canChangeFilter
        showAll.isEnabled = canChangeFilter
    }

    fun setAreaVisible(visible: Boolean) = controller.setAreaVisible(visible)
    fun reset() = controller.reset()
    fun cancelPendingSelection() = controller.cancelPendingSelection()
    fun handleTuiSessionChanged(sessionId: String?) = controller.handleTuiSessionChanged(sessionId)
    fun clearSelection() = controller.clearSelection()
    fun createSession() = controller.createSession()
    fun renameSession(session: SessionListItem, newTitle: String) = controller.renameSession(session, newTitle)
    fun deleteSession(session: SessionListItem) = controller.deleteSession(session)
    override fun dispose() = controller.dispose()
}

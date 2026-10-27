package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.OpenCodeExecutableResolutionState
import com.ashotn.opencode.relay.OpenCodeInfoChangedListener
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettings.TerminalEngine
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.settings.effectiveForIde
import com.ashotn.opencode.relay.terminal.ClassicTuiPanel
import com.ashotn.opencode.relay.terminal.ReworkedTuiPanel
import com.ashotn.opencode.relay.terminal.TuiPanel
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Graphics
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.SwingConstants
import javax.swing.plaf.basic.BasicSplitPaneDivider
import javax.swing.plaf.basic.BasicSplitPaneUI

class OpenCodeToolWindowPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {

    companion object {
        private const val TOOL_WINDOW_ID = "OpenCode Relay"

        fun getInstance(project: Project): OpenCodeToolWindowPanel? =
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)
                ?.contentManagerIfCreated?.contents
                ?.mapNotNull { it.component as? OpenCodeToolWindowPanel }
                ?.firstOrNull()

        /** Installs a theme-adaptive, 1px divider on [pane] so it matches the IDE border color. */
        fun applyThemedDivider(pane: JSplitPane) {
            pane.setUI(object : BasicSplitPaneUI() {
                override fun createDefaultDivider(): BasicSplitPaneDivider =
                    object : BasicSplitPaneDivider(this) {
                        override fun paint(g: Graphics) {
                            g.color = JBColor.border()
                            g.fillRect(0, 0, width, height)
                        }
                    }
            })
            pane.border = null
        }
    }

    private var tuiPanel: TuiPanel = createTuiPanel()
    private var activeTuiEngine: TerminalEngine = configuredTuiEngine()
    private val syncScheduled = AtomicBoolean(false)
    private val plugin = OpenCodePlugin.getInstance(project)
    private var expandedDividerLocation: Int? = null
    private var clientExited = false
    private var disposed = false
    private val terminalContent = JPanel(BorderLayout())
    private val sessionsPanel = SessionsPanel(project)
    private val reviewPanel = createReviewPlaceholder()

    // Split pane that stacks content (top) and TUI (bottom).
    private val splitPane = JSplitPane(JSplitPane.VERTICAL_SPLIT, reviewPanel, terminalContent).apply {
        // resizeWeight = 0.0: all resize delta goes to the bottom (terminal) panel.
        // This means when the tool window grows, the terminal expands rather than
        // the session/file section, making the terminal the priority for new space.
        resizeWeight = 0.0
        isContinuousLayout = true
        border = null
        dividerSize = JBUI.scale(2)
        terminalContent.minimumSize = JBUI.size(0, 120)
        applyThemedDivider(this)
    }

    init {
        add(splitPane, BorderLayout.CENTER)
        Disposer.register(plugin, this)
        Disposer.register(this, sessionsPanel)
        project.messageBus.connect(this).subscribe(
            OpenCodeInfoChangedListener.TOPIC,
            OpenCodeInfoChangedListener { restartTerminal() },
        )
        project.messageBus.connect(this).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { old, new ->
                swapTuiPanelIfEngineChanged()
                if (!old.inlineTerminalEnabled && new.inlineTerminalEnabled) clientExited = false
                if (old.serverEnvironmentVariables != new.serverEnvironmentVariables) {
                    sessionsPanel.reset()
                    tuiPanel.stop()
                    clientExited = false
                }
                requestSyncCard()
            },
        )
        project.messageBus.connect(this).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(toolWindow: ToolWindow) {
                    if (toolWindow.id == TOOL_WINDOW_ID) requestSyncCard()
                }
            },
        )
        syncCard()
    }

    fun restartTerminal() {
        if (disposed || project.isDisposed) return
        tuiPanel.stop()
        clientExited = false
        requestSyncCard()
    }

    private fun requestSyncCard() {
        if (disposed || project.isDisposed) return
        if (!syncScheduled.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater {
            syncScheduled.set(false)
            if (!disposed && !project.isDisposed) syncCard()
        }
    }

    private fun syncCard() {
        if (disposed || project.isDisposed) return
        val settings = OpenCodeSettings.getInstance(project)
        val inlineTerminal = plugin.executableResolutionState is OpenCodeExecutableResolutionState.Resolved &&
                settings.inlineTerminalEnabled
        val toolWindowVisible = ToolWindowManager.getInstance(project)
            .getToolWindow(TOOL_WINDOW_ID)
            ?.isVisible == true

        if (inlineTerminal && !clientExited && !tuiPanel.isStarted && toolWindowVisible) {
            tuiPanel.startIfNeeded()
            if (!tuiPanel.isStarted) clientExited = true
        } else if (!inlineTerminal) {
            tuiPanel.stop()
        }

        if (settings.sessionsSectionVisible || !settings.inlineTerminalEnabled) {
            restoreSplitView()
        } else {
            if (splitPane.dividerSize > 0) {
                expandedDividerLocation = splitPane.dividerLocation
            }
            collapseSplit(showTopSection = false, dividerLocation = 0)
        }

        sessionsPanel.setAreaVisible(toolWindowVisible && reviewPanel.isVisible)
        buildContent()
    }

    private fun collapseSplit(showTopSection: Boolean, dividerLocation: Int) {
        reviewPanel.isVisible = showTopSection
        splitPane.dividerSize = 0
        splitPane.dividerLocation = dividerLocation
    }

    private fun restoreSplitView() {
        reviewPanel.isVisible = true
        if (splitPane.dividerSize == 0) {
            splitPane.dividerSize = JBUI.scale(2)
            splitPane.dividerLocation = expandedDividerLocation ?: -1
        }
    }

    fun focusTerminal() {
        tuiPanel.focusTerminal()
    }

    val isTerminalRunning: Boolean
        get() = tuiPanel.isStarted

    fun pasteText(text: String): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        // File names must not inject terminal controls or terminate bracketed paste.
        if (text.isBlank() || text.any { it.isISOControl() }) return false
        // shortcut: paste follows native input focus, replace with a client-targeted draft API when available.
        return tuiPanel.pasteText(text)
    }

    /**
     * If the user changed the terminal engine in settings, tears down the current
     * [tuiPanel], swaps in a fresh instance backed by the new engine, and re-wires
     * it into the split pane — all without requiring an IDE restart.
     */
    private fun swapTuiPanelIfEngineChanged() {
        val configuredEngine = configuredTuiEngine()
        if (configuredEngine == activeTuiEngine) return

        Disposer.dispose(tuiPanel)
        terminalContent.removeAll()

        val newPanel = createTuiPanel()
        newPanel.component.minimumSize = JBUI.size(0, 120)
        tuiPanel = newPanel
        activeTuiEngine = configuredEngine
        clientExited = false
    }

    private fun buildContent() {
        val screen = when (plugin.executableResolutionState) {
            OpenCodeExecutableResolutionState.Resolving -> ResolvingExecutablePanel()
            OpenCodeExecutableResolutionState.NotFound -> NotInstalledPanel()
            is OpenCodeExecutableResolutionState.Resolved -> {
                if (!OpenCodeSettings.getInstance(project).inlineTerminalEnabled) {
                    JLabel("Enable the embedded terminal in OpenCode Relay settings.", SwingConstants.CENTER)
                } else if (tuiPanel.isStarted) {
                    tuiPanel.component
                } else JPanel(BorderLayout()).apply {
                    add(JLabel("OpenCode client is stopped.", SwingConstants.CENTER), BorderLayout.NORTH)
                    add(tuiPanel.component, BorderLayout.CENTER)
                    add(
                        JButton("Start OpenCode").apply { addActionListener { restartTerminal() } },
                        BorderLayout.SOUTH
                    )
                }
            }
        }

        terminalContent.removeAll()
        terminalContent.add(screen, BorderLayout.CENTER)
        revalidate()
        repaint()
    }

    private fun createReviewPlaceholder(): JSplitPane {
        val filesPanel = JPanel(BorderLayout()).apply {
            add(JLabel("Files").apply {
                border = JBUI.Borders.empty(4, 8)
                isEnabled = false
            }, BorderLayout.NORTH)
            val list = JBList<String>().apply {
                isEnabled = false
                emptyText.text = "Awaiting V2 support"
                visibleRowCount = 3
            }
            add(JBScrollPane(list), BorderLayout.CENTER)
            minimumSize = JBUI.size(60, 60)
        }
        return JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sessionsPanel, filesPanel).apply {
            resizeWeight = 0.85
            isContinuousLayout = true
            dividerSize = JBUI.scale(2)
            applyThemedDivider(this)
        }
    }

    /** Creates the terminal panel for the configured [OpenCodeSettings.terminalEngine]. */
    private fun createTuiPanel(): TuiPanel {
        val onTerminated = {
            if (!disposed && !project.isDisposed) {
                clientExited = true
                requestSyncCard()
            }
        }
        return when (configuredTuiEngine()) {
            TerminalEngine.CLASSIC -> ClassicTuiPanel(project, this, onTerminated)
            TerminalEngine.REWORKED -> ReworkedTuiPanel(project, this, onTerminated)
        }
    }

    private fun configuredTuiEngine(): TerminalEngine =
        OpenCodeSettings.getInstance(project).terminalEngine.effectiveForIde()

    override fun dispose() {
        if (disposed) return
        disposed = true
    }
}

package com.ashotn.opencode.relay.toolwindow

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class GitAvailabilityBanner : JPanel(BorderLayout(JBUI.scale(8), 0)) {
    enum class Status(val message: String?) {
        READY(null),
        GIT_UNAVAILABLE(
            "OpenCode can't find Git.<br>Change tracking, diffs, and undo require Git.<br>" +
                "Install Git or add it to OpenCode's PATH, then restart the OpenCode service and click <b>Check again</b>.",
        ),
        NO_REPOSITORY(
            "Git isn't initialized for this project.<br>" +
                "OpenCode can still edit files, but change tracking, diffs, and undo require Git.<br>" +
                "Initialize Git, then click <b>Check again</b>.",
        ),
        REFRESH_REQUIRED(
            "Git is initialized, but OpenCode needs to refresh its Git support.<br>" +
                "Click <b>Check again</b> to enable change tracking, diffs, and undo for new edits.",
        ),
    }

    private val message = JBLabel()
    private val checkAgain = JButton("Check again").apply { addActionListener { onCheckAgain?.invoke() } }
    var onCheckAgain: (() -> Unit)? = null

    init {
        isVisible = false
        border = JBUI.Borders.empty(4)
        add(message, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            add(checkAgain)
            add(JButton("Dismiss").apply { addActionListener { showStatus(null) } })
        }, BorderLayout.EAST)
    }

    fun showStatus(status: Status?) {
        message.text = status?.message?.let { "<html>$it</html>" }
        isVisible = status?.message != null
        revalidate()
        repaint()
    }

    fun setChecking(checking: Boolean) {
        checkAgain.isEnabled = !checking
    }
}

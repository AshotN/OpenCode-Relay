package com.ashotn.opencode.relay.toolwindow

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JPanel

internal class GitAvailabilityBanner : JPanel(BorderLayout(JBUI.scale(8), 0)) {
    init {
        isVisible = false
        border = JBUI.Borders.empty(4)
        add(JBLabel(
            "<html>Git is unavailable on the OpenCode server; file-change tracking may not work.<br>" +
                "Run <code>/restart</code> in the TUI to restart the shared service.<br>" +
                "If this persists, make Git available on the TUI's PATH and restart again.</html>",
        ), BorderLayout.CENTER)
        add(JButton("Dismiss").apply { addActionListener { showStatus(null) } }, BorderLayout.EAST)
    }

    fun showStatus(available: Boolean?) {
        isVisible = available == false
        revalidate()
        repaint()
    }
}

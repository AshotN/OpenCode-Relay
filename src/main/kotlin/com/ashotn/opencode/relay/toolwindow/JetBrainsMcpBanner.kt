package com.ashotn.opencode.relay.toolwindow

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import kotlin.time.Duration.Companion.milliseconds

internal class JetBrainsMcpBanner(project: Project) : JPanel(BorderLayout(JBUI.scale(8), 0)), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val message = JBLabel()
    private var warningJob: Job? = null
    var onRetryRequested: (() -> Unit)? = null

    init {
        isVisible = false
        border = JBUI.Borders.empty(4)
        add(message, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            add(JButton("MCP Settings").apply {
                addActionListener {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, "MCP Server")
                    onRetryRequested?.invoke()
                }
            })
            add(JButton("Retry").apply { addActionListener { onRetryRequested?.invoke() } })
        }, BorderLayout.EAST)
    }

    fun cancelPendingWarning() {
        warningJob?.cancel()
    }

    fun showStatus(text: String?) {
        cancelPendingWarning()
        if (text == null) {
            isVisible = false
            return
        }

        warningJob = scope.launch {
            delay(500.milliseconds)
            message.text = "<html>$text</html>"
            isVisible = true
            revalidate()
        }
    }

    override fun dispose() {
        scope.cancel()
    }
}

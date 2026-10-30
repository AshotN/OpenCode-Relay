package com.ashotn.opencode.relay.util

import com.ashotn.opencode.relay.actions.ActionStrings
import com.ashotn.opencode.relay.toolwindow.OpenCodeToolWindowPanel
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

fun AnActionEvent.isOpenCodeTerminalRunning(action: AnAction): Boolean {
    val project = project ?: return false
    return updateSession.compute(action, "terminalRunning", ActionUpdateThread.EDT) {
        OpenCodeToolWindowPanel.getInstance(project)?.isTerminalRunning == true
    }
}

fun AnActionEvent.applyStrings(strings: ActionStrings, enabled: Boolean) {
    presentation.isEnabled = enabled
    presentation.text = strings.text
    presentation.description = if (enabled) strings.description else strings.disabledDescription
}

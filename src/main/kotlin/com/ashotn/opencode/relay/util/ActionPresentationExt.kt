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

/**
 * Applies the enabled state and the correct [ActionStrings] text/description to this
 * action event's presentation in one call
 */
fun AnActionEvent.applyStrings(strings: ActionStrings, enabled: Boolean) {
    presentation.isEnabled = enabled
    presentation.text = if (enabled) strings.text else strings.disabledText
    presentation.description = if (enabled) strings.description else strings.disabledDescription
}

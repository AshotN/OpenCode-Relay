package com.ashotn.opencode.relay.actions

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction

class ClearSelectedSessionAction : DumbAwareAction(AllIcons.Actions.ClearCash) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(RenameSessionAction.SESSIONS_PANEL)?.selectedSession != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(RenameSessionAction.SESSIONS_PANEL)?.clearSelection()
    }
}

package com.ashotn.opencode.relay.actions

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction

class AutoRenameSessionAction : DumbAwareAction(AllIcons.Actions.InlayRenameInNoCodeFiles) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val panel = e.getData(RenameSessionAction.SESSIONS_PANEL)
        e.presentation.isEnabled = panel?.selectedSession != null && !panel.isBusy
    }

    override fun actionPerformed(e: AnActionEvent) {
        val panel = e.getData(RenameSessionAction.SESSIONS_PANEL) ?: return
        val session = panel.selectedSession ?: return
        panel.renameSession(session, "")
    }
}

package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.util.applyStrings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.AnimatedIcon

class NewSessionAction : DumbAwareAction(AllIcons.General.Add) {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val panel = e.getData(RenameSessionAction.SESSIONS_PANEL)
        if (panel?.isCreating == true) {
            e.presentation.icon = AnimatedIcon.Default.INSTANCE
            e.presentation.isEnabled = false
            e.presentation.text = "Creating…"
            return
        }
        e.presentation.icon = AllIcons.General.Add
        e.applyStrings(ActionStrings.NEW_SESSION, panel != null && !panel.isBusy)
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(RenameSessionAction.SESSIONS_PANEL)?.createSession()
    }
}

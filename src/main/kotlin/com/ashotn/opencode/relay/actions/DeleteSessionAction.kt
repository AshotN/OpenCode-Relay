package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.util.applyStrings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.ui.AnimatedIcon

class DeleteSessionAction : DumbAwareAction(AllIcons.Actions.GC) {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val panel = e.getData(RenameSessionAction.SESSIONS_PANEL)
        if (panel?.isDeleting == true) {
            e.presentation.icon = AnimatedIcon.Default.INSTANCE
            e.presentation.isEnabled = false
            e.presentation.text = "Deleting…"
            return
        }
        e.presentation.icon = AllIcons.Actions.GC
        e.applyStrings(ActionStrings.DELETE_SESSION, panel?.selectedSession != null && !panel.isBusy)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val panel = e.getData(RenameSessionAction.SESSIONS_PANEL) ?: return
        if (panel.isBusy) return

        val session = panel.selectedSession ?: return
        val answer = Messages.showYesNoDialog(
            e.project,
            "Delete \"${session.displayTitle}\" and its child sessions permanently?\n" +
                    "Their conversation history will be deleted. Changes to project files will not be reverted.",
            "Delete Session",
            "Delete",
            Messages.getCancelButton(),
            Messages.getWarningIcon(),
        )
        if (answer == Messages.YES) panel.deleteSession(session)
    }
}

package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.toolwindow.SessionsPanel
import com.ashotn.opencode.relay.util.applyStrings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.AnimatedIcon

class RenameSessionAction : DumbAwareAction(AllIcons.Actions.InlayRenameInNoCodeFiles) {
    companion object {
        internal val SESSIONS_PANEL = DataKey.create<SessionsPanel>("opencode.relay.sessionsPanel")
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val panel = e.getData(SESSIONS_PANEL)
        if (panel?.isRenaming == true) {
            e.presentation.icon = AnimatedIcon.Default.INSTANCE
            e.presentation.isEnabled = false
            e.presentation.text = "Renaming…"
            return
        }
        e.presentation.icon = AllIcons.Actions.InlayRenameInNoCodeFiles
        e.applyStrings(ActionStrings.RENAME_SESSION, panel?.selectedSession != null && !panel.isBusy)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val panel = e.getData(SESSIONS_PANEL) ?: return
        if (panel.isBusy) return
        val session = panel.selectedSession ?: return
        val currentTitle = session.displayTitle

        val dialog = Messages.InputDialog(
            e.project,
            "Enter new session name:",
            "Rename Session",
            null,
            currentTitle,
            null,
            arrayOf(Messages.getOkButton(), Messages.getCancelButton(), "Auto"),
            0,
        )
        dialog.show()
        val newTitle = when (dialog.exitCode) {
            DialogWrapper.OK_EXIT_CODE -> dialog.textField.text
                .takeIf { it.isNotBlank() && it != currentTitle } ?: return

            DialogWrapper.NEXT_USER_EXIT_CODE -> ""
            else -> return
        }

        panel.renameSession(session, newTitle)
    }
}

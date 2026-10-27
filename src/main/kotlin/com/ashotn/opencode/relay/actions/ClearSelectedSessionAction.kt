package com.ashotn.opencode.relay.actions

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.project.DumbAwareAction
import javax.swing.JList

class ClearSelectedSessionAction : DumbAwareAction(AllIcons.Actions.ClearCash) {
    companion object {
        internal val SESSION_LIST = DataKey.create<JList<*>>("opencode.relay.sessionList")
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(SESSION_LIST)?.isSelectionEmpty == false
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(SESSION_LIST)?.clearSelection()
    }
}

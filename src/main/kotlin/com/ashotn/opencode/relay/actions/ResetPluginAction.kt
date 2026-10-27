package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.toolwindow.OpenCodeToolWindowPanel
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

class ResetPluginAction(private val project: Project) : AnAction(
    "Restart OpenCode Client",
    "Restart this terminal client without stopping the shared server",
    AllIcons.Actions.Restart,
), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = OpenCodePlugin.getInstance(project).openCodeInfo != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        ToolWindowManager.getInstance(project).getToolWindow("OpenCode Relay")?.contentManager?.contents
            ?.mapNotNull { it.component as? OpenCodeToolWindowPanel }
            ?.forEach { it.restartTerminal() }
    }
}

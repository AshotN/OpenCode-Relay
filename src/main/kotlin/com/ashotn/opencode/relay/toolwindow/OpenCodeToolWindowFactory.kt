package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.ActionStrings
import com.ashotn.opencode.relay.actions.OpenSettingsAction
import com.ashotn.opencode.relay.actions.ResetPluginAction
import com.ashotn.opencode.relay.actions.ToggleBraveModeAction
import com.ashotn.opencode.relay.actions.ToggleSessionsSectionAction
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import javax.swing.Icon

class OpenCodeToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = OpenCodeToolWindowPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(
            listOf(
                ToggleSessionsSectionAction(project),
                ToggleBraveModeAction(project),
                unavailableLauncher(ActionStrings.OPEN_TERMINAL.text, AllIcons.Debugger.Console),
                unavailableLauncher(ActionStrings.OPEN_BROWSER.text, AllIcons.Toolwindows.WebToolWindow),
                ResetPluginAction(project),
                OpenSettingsAction(project),
            )
        )
    }

    private fun unavailableLauncher(text: String, icon: Icon) =
        object : DumbAwareAction(text, "Awaiting V2 support", icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = false
            }

            override fun actionPerformed(e: AnActionEvent) = Unit
        }
}

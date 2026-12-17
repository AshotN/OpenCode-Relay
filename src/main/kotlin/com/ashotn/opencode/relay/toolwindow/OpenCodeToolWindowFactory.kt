package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.actions.OpenBrowserAction
import com.ashotn.opencode.relay.actions.OpenSettingsAction
import com.ashotn.opencode.relay.actions.OpenTerminalAction
import com.ashotn.opencode.relay.actions.ResetPluginAction
import com.ashotn.opencode.relay.actions.ToggleBraveModeAction
import com.ashotn.opencode.relay.actions.ToggleSessionsSectionAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

class OpenCodeToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = OpenCodeToolWindowPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(
            listOf(
                ToggleSessionsSectionAction(project),
                ToggleBraveModeAction(project),
                OpenTerminalAction(project),
                OpenBrowserAction(project),
                ResetPluginAction(project),
                OpenSettingsAction(project),
            )
        )
    }
}

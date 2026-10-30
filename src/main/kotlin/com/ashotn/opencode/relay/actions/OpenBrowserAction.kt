package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.util.applyStrings
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.TooltipDescriptionProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import java.net.URI

class OpenBrowserAction(
    private val project: Project,
    private val browse: (URI) -> Unit = { BrowserUtil.browse(it) },
) : AnAction(
    ActionStrings.OPEN_BROWSER.text,
    ActionStrings.OPEN_BROWSER.description,
    AllIcons.Toolwindows.WebToolWindow
), DumbAware, TooltipDescriptionProvider {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.applyStrings(ActionStrings.OPEN_BROWSER, !project.isDisposed)
    }

    override fun actionPerformed(e: AnActionEvent) {
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val client = ManagedServiceClient()
            val result = client.readConnection(project).flatMap { connection ->
                if (connection == null) ApiResult.Success(null) else client.pairBrowser(connection)
            }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (result is ApiResult.Success && result.value != null) {
                    browse(result.value)
                } else {
                    project.showNotification(
                        "Cannot open OpenCode in browser",
                        "Unable to connect to the native service.",
                        NotificationType.ERROR,
                    )
                }
            }
        }
    }
}

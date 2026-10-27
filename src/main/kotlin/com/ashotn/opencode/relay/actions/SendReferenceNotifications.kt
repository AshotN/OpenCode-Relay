package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.toolwindow.OpenCodeToolWindowPanel
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project

private const val SEND_REFERENCE_SUCCESS_DO_NOT_ASK_ID = "opencode.relay.sendReferenceSuccess"
private const val SEND_REFERENCE_SUCCESS_DO_NOT_ASK_DISPLAY_NAME = "OpenCode: File or folder references sent"

internal fun Project.sendReferenceToTerminal(text: String, title: String, label: String, failureTitle: String) {
    try {
        if (OpenCodeToolWindowPanel.getInstance(this)?.pasteText(text) == true) {
            showSendReferenceSuccessNotification(title, "$label appended to the active session's prompt.")
        }
    } catch (e: Exception) {
        if (e is ControlFlowException) throw e
        logger<OpenCodeToolWindowPanel>().warn("Failed to paste a reference into the embedded terminal", e)
        showNotification(
            failureTitle,
            "Could not reach the OpenCode server.",
            NotificationType.ERROR,
        )
    }
}

internal fun Project.showSendReferenceSuccessNotification(title: String, content: String) {
    showNotification(title, content, NotificationType.INFORMATION) {
        configureDoNotAskOption(
            SEND_REFERENCE_SUCCESS_DO_NOT_ASK_ID,
            SEND_REFERENCE_SUCCESS_DO_NOT_ASK_DISPLAY_NAME,
        )
    }
}

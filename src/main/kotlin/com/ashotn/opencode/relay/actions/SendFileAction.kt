package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.util.applyStrings
import com.ashotn.opencode.relay.util.isOpenCodeTerminalRunning
import com.ashotn.opencode.relay.util.toProjectRelativePath
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.vfs.VirtualFile

/**
 * Action that appends an @path file reference to the TUI's prompt input buffer.
 *
 * Editor action that sends a reference to the file currently open in the editor.
 *
 * Sends references only — no file content is embedded in the prompt.
 * Uses terminal paste until OpenCode exposes a client-targeted draft insertion API.
 */
class SendFileAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val ready = e.isOpenCodeTerminalRunning(this)
        val hasFile = resolveFiles(e).isNotEmpty()
        e.presentation.isVisible = hasFile
        e.presentation.icon = AllIcons.FileTypes.Any_type
        e.applyStrings(ActionStrings.SEND_FILE, ready && hasFile)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val files = resolveFiles(e)
        if (files.isEmpty()) return

        val projectBase = project.basePath
        val ref = files.joinToString(" ") { file ->
            val relativePath = projectBase?.let { file.path.toProjectRelativePath(it) } ?: file.path
            "@$relativePath"
        } + " "

        val label = if (files.size == 1) "File reference" else "${files.size} file references"
        project.sendReferenceToTerminal(ref, "File sent to OpenCode", label, "Failed to send file")
    }

    private fun resolveFiles(e: AnActionEvent): List<VirtualFile> {
        e.getData(CommonDataKeys.EDITOR) ?: return emptyList()

        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        return if (file != null && !file.isDirectory) listOf(file) else emptyList()
    }
}

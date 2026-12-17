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

/**
 * Pastes an @path#start-end textual reference into the embedded TUI without submitting.
 * No file content is embedded and no native attachment is created.
 */
class SendSelectionAction : AnAction(), DumbAware {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val ready = e.isOpenCodeTerminalRunning(this)
        val hasEditor = editor != null

        // Hide and disable entirely outside editors so Project View actions can use the same shortcut.
        e.presentation.isVisible = hasEditor
        e.presentation.icon = AllIcons.Actions.Upload
        e.applyStrings(ActionStrings.SEND_SELECTION, ready && hasEditor)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return

        val document = editor.document
        val selectionModel = editor.selectionModel

        val startLine: Int
        val endLine: Int
        if (selectionModel.hasSelection()) {
            startLine = document.getLineNumber(selectionModel.selectionStart) + 1
            // Use selectionEnd - 1 so a cursor parked at column 0 of the next line doesn't
            // inflate the range by one (e.g. selecting lines 1–3 ending at line 4 offset 0).
            endLine =
                document.getLineNumber((selectionModel.selectionEnd - 1).coerceAtLeast(selectionModel.selectionStart)) + 1
        } else {
            // No selection — fall back to the line the caret is on
            val caretLine = document.getLineNumber(editor.caretModel.offset) + 1
            startLine = caretLine
            endLine = caretLine
        }

        val virtualFile = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(document)
        val relativePath = virtualFile?.path?.let { path ->
            project.basePath?.let { base -> path.toProjectRelativePath(base) } ?: path
        } ?: return

        val lineAnchor = if (startLine == endLine) "#$startLine" else "#$startLine-$endLine"
        val ref = "@$relativePath$lineAnchor "

        project.sendReferenceToTerminal(ref, "Selection sent to OpenCode", "File reference", "Failed to send selection")
    }
}

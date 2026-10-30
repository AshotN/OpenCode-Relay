package com.ashotn.opencode.relay.toolwindow

import com.intellij.diff.util.DiffDrawUtil
import com.ashotn.opencode.relay.settings.REMOVED_LINES_ATTRIBUTES
import com.intellij.diff.util.TextDiffTypeFactory
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.impl.ContextMenuPopupHandler
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.project.DumbAwareAction
import java.awt.Dimension

private val removedLinesType =
    TextDiffTypeFactory.TextDiffTypeImpl(REMOVED_LINES_ATTRIBUTES, "OpenCode — Deleted lines")

internal fun addDeletedLines(editor: Editor, hunk: InlineHunk, parent: Disposable, onDismiss: () -> Unit = {}) {
    val owner = Disposer.newDisposable("OpenCode deleted block")
    Disposer.register(parent, owner)
    val factory = EditorFactory.getInstance()
    // The terminal newline ends the last removed row; it is not another display row.
    val viewer =
        factory.createViewer(factory.createDocument(hunk.removedText.removeSuffix("\n")), editor.project) as EditorEx
    Disposer.register(owner) { factory.releaseEditor(viewer) }
    viewer.document.setReadOnly(true)
    val dismiss = DumbAwareAction.create("Dismiss") {
        editor.inlayModel.execute(true) { Disposer.dispose(owner) }
        onDismiss()
    }
    viewer.installPopupHandler(ContextMenuPopupHandler.Simple(DefaultActionGroup(dismiss)))
    viewer.colorsScheme = editor.colorsScheme
    viewer.settings.apply {
        setTabSize(editor.settings.getTabSize(editor.project))
        isLineNumbersShown = false
        isLineMarkerAreaShown = false
        isFoldingOutlineShown = false
        isRightMarginShown = false
        isCaretRowShown = false
        additionalLinesCount = 0
        additionalColumnsCount = 0
    }
    viewer.setHorizontalScrollbarVisible(false)
    viewer.setVerticalScrollbarVisible(false)
    viewer.markupModel.addRangeHighlighter(
        REMOVED_LINES_ATTRIBUTES,
        0,
        viewer.document.textLength,
        DiffDrawUtil.DEFAULT_LAYER,
        HighlighterTargetArea.LINES_IN_RANGE,
    )
    viewer.component.preferredSize =
        Dimension(editor.contentComponent.width, editor.lineHeight * viewer.document.lineCount)

    val document = editor.document
    val atEnd = hunk.startLine >= document.lineCount
    val offset = if (atEnd) document.textLength else document.getLineStartOffset(hunk.startLine)
    val manager = EditorEmbeddedComponentManager.getInstance()
    val inlay = manager.addComponent(
        editor as EditorEx,
        viewer.component,
        EditorEmbeddedComponentManager.Properties(
            EditorEmbeddedComponentManager.ResizePolicy.none(), null, atEnd, !atEnd, 0, offset,
        ),
    )
    if (inlay != null) Disposer.register(owner) { inlay.dispose() }

    val markers = DiffDrawUtil.createHighlighter(editor, hunk.startLine, hunk.startLine, removedLinesType, false)
    markers.forEach {
        it.errorStripeTooltip = "OpenCode — Latest turn"
    }

    Disposer.register(owner) { markers.forEach { it.dispose() } }
}

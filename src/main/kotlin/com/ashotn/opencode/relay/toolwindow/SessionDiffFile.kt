package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.session.SessionChangeScope
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.EditorDiffViewer
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.editor.DiffEditorViewerFileEditor
import com.intellij.diff.editor.DiffViewerVirtualFile
import com.intellij.diff.impl.DiffRequestProcessor
import com.intellij.diff.impl.DiffRequestProcessorListener
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.MessageDiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.DocumentUtil
import java.awt.EventQueue
import java.awt.event.InputEvent

internal data class SessionDiffContext(val sessionId: String, val scope: SessionChangeScope)

internal class SessionDiffFile(
    val owner: Any,
    var session: SessionListItem,
    val context: SessionDiffContext,
    val nativePath: String,
    val compareWithCurrent: Boolean = false,
) : DiffViewerVirtualFile(nativePath.substringAfterLast('/')) {
    var live = true
    var request: DiffRequest = MessageDiffRequest("Loading recorded changes…")
        private set

    override fun createViewer(project: Project): DiffRequestProcessor = Processor(project)

    override fun getName() = request.title ?: super.getName()

    fun update(project: Project, diff: SessionChangeDiff, source: VirtualFile?) {
        val workingContent = if (compareWithCurrent) {
            source?.takeIf { it.isValid }?.let { DiffContentFactory.getInstance().createDocument(project, it) }
        } else null
        if (compareWithCurrent && workingContent == null) {
            unavailable(project, "Current text file unavailable.")
            return
        }
        val scopeLabel = if (context.scope == SessionChangeScope.WHOLE_SESSION) "Whole session" else "Latest turn"
        val comparison = if (compareWithCurrent) " — Before → Current file" else ""
        val title = "$nativePath — $scopeLabel$comparison — ${session.displayTitle} [${session.id}]"
        val current = request as? ContentDiffRequest
        // Only historical snapshots may be rewritten; the working document belongs to the user.
        val snapshotTexts = if (compareWithCurrent) listOf(diff.before) else listOf(diff.before, diff.after)
        val snapshotContents = current?.contents?.take(snapshotTexts.size)?.map { it as DocumentContent }
        val canReuseRequest = snapshotContents != null && current.title == title &&
            (!compareWithCurrent || (current.contents[1] as? DocumentContent)?.document === workingContent?.document) &&
            snapshotContents.zip(snapshotTexts).all { (content, text) ->
                content.highlightFile == source && content.lineSeparator == StringUtil.detectSeparators(text)
            }
        if (canReuseRequest) {
            refreshSnapshots(project, snapshotContents, snapshotTexts)
        } else {
            replace(project, createRequest(project, diff, source, workingContent, title, scopeLabel))
        }
    }

    private fun refreshSnapshots(project: Project, contents: List<DocumentContent>, texts: List<String>) {
        val changed = contents.zip(texts.map { StringUtil.convertLineSeparators(it) }).filter { (content, text) ->
            !content.document.immutableCharSequence.contentEquals(text)
        }
        if (changed.isEmpty()) return
        // Keep the viewer (including its asynchronous rediff/scroll state) for ordinary text updates.
        val editorStates = processors(project).flatMap { it.viewEditors }.map { EditorState(it) }
        DocumentUtil.writeInRunUndoTransparentAction {
            changed.forEach { (content, text) ->
                val document = content.document
                document.setReadOnly(false)
                try {
                    document.setText(text)
                } finally {
                    document.setReadOnly(true)
                }
            }
        }
        editorStates.forEach { it.restore() }
    }

    private fun createRequest(
        project: Project,
        diff: SessionChangeDiff,
        source: VirtualFile?,
        workingContent: DocumentContent?,
        title: String,
        scopeLabel: String,
    ): SimpleDiffRequest {
        val factory = DiffContentFactory.getInstance()
        val type = FileTypeManager.getInstance().getFileTypeByFileName(nativePath.substringAfterLast('/'))
        fun content(text: String) = if (source != null) factory.create(project, text, source)
        else factory.create(project, text, type)
        return SimpleDiffRequest(
            title, content(diff.before),
            if (compareWithCurrent) workingContent!! else content(diff.after),
            "Before — $scopeLabel", if (compareWithCurrent) "Current file" else "After — $scopeLabel"
        ).apply {
            if (compareWithCurrent) {
                putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, false))
            } else putUserData(DiffUserDataKeys.FORCE_READ_ONLY, true)
        }
    }

    fun unavailable(project: Project, message: String) {
        if ((request as? MessageDiffRequest)?.message == message) return
        replace(project, MessageDiffRequest(request.title, message))
    }

    private fun processors(project: Project) = FileEditorManager.getInstance(project).getAllEditors(this)
        .filterIsInstance<DiffEditorViewerFileEditor>().mapNotNull { it.editorViewer as? Processor }

    private fun replace(project: Project, next: DiffRequest) {
        request = next
        processors(project).forEach { it.replace() }
    }

    private inner class Processor(project: Project) : DiffRequestProcessor(project, this@SessionDiffFile) {
        private var viewerListeners: Disposable? = null
        private var replacementStates: List<EditorState>? = null

        init {
            addListener(object : DiffRequestProcessorListener {
                override fun onViewerChanged() {
                    viewerListeners?.let { Disposer.dispose(it) }
                    viewerListeners = null
                    // Let native editing manage caret/undo, including unified view's synthetic document.
                    if (compareWithCurrent) {
                        replacementStates = null
                        return
                    }
                    val listeners = Disposer.newDisposable()
                    viewerListeners = listeners
                    Disposer.register(this@Processor, listeners)
                    viewEditors.forEachIndexed { index, editor ->
                        val initial = replacementStates?.getOrNull(index)?.takeIf { editor.document.textLength == 0 }
                        preserveStateOnDocumentChange(editor, listeners, initial)
                    }
                    replacementStates = null
                }
            }, this)
        }

        val viewEditors: List<Editor>
            get() = (activeViewer as? EditorDiffViewer)?.editors.orEmpty()

        override fun updateRequest(force: Boolean, scrollToChangePolicy: DiffUserDataKeysEx.ScrollToPolicy?) {
            applyRequest(request, force, scrollToChangePolicy)
        }

        fun replace() {
            val editors = viewEditors
            val editorStates = editors.map { EditorState(it) }
            // New viewers rediff later; explicitly seed their initial caret rather than jumping to the first change.
            request.putUserData(
                DiffUserDataKeysEx.EDITORS_CARET_POSITION,
                editors.map { it.caretModel.logicalPosition }.toTypedArray().takeIf { it.isNotEmpty() })
            replacementStates = editorStates
            applyRequest(request, false, null, true)
            editorStates.zip(viewEditors).forEach { (state, editor) -> state.restore(editor) }
        }

        private fun preserveStateOnDocumentChange(editor: Editor, disposable: Disposable, initial: EditorState?) {
            var userInputRevision = 0
            var initialState = initial
            fun recordUserInput() {
                if (EventQueue.getCurrentEvent() is InputEvent) userInputRevision++
            }
            editor.caretModel.addCaretListener(object : CaretListener {
                override fun caretPositionChanged(event: CaretEvent) = recordUserInput()
            }, disposable)
            editor.selectionModel.addSelectionListener(object : SelectionListener {
                override fun selectionChanged(event: SelectionEvent) = recordUserInput()
            }, disposable)
            editor.scrollingModel.addVisibleAreaListener({ recordUserInput() }, disposable)
            editor.document.addDocumentListener(object : DocumentListener {
                private var state: EditorState? = null

                override fun beforeDocumentChange(event: DocumentEvent) {
                    state = initialState?.takeIf { userInputRevision == 0 } ?: EditorState(editor)
                    initialState = null
                }

                override fun documentChanged(event: DocumentEvent) {
                    val savedState = state ?: return
                    val documentStamp = event.document.modificationStamp
                    val savedUserInputRevision = userInputRevision
                    // Unified diff finishes rebuilding after the document event, not when its source text changes.
                    ApplicationManager.getApplication().invokeLater({
                        if (!isDisposed && viewerListeners === disposable && !editor.isDisposed &&
                            editor.document.modificationStamp == documentStamp && userInputRevision == savedUserInputRevision
                        ) savedState.restore()
                    }, ModalityState.any())
                }
            }, disposable)
        }
    }

    private class EditorState(private val editor: Editor) {
        private val caretsAndSelections = editor.caretModel.caretsAndSelections
        private val horizontalScrollOffset = editor.scrollingModel.horizontalScrollOffset
        private val verticalScrollOffset = editor.scrollingModel.verticalScrollOffset

        fun restore(target: Editor = editor) {
            if (target.isDisposed) return
            target.caretModel.caretsAndSelections = caretsAndSelections
            target.scrollingModel.disableAnimation()
            try {
                target.scrollingModel.scrollHorizontally(horizontalScrollOffset)
                target.scrollingModel.scrollVertically(verticalScrollOffset)
            } finally {
                target.scrollingModel.enableAnimation()
            }
        }
    }
}

package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.session.SessionTurnAnchor
import com.ashotn.opencode.relay.api.session.isCrossLocationDiff
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.intellij.diff.util.DiffDrawUtil
import com.intellij.diff.util.TextDiffType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

internal class SessionInlineDiff(
    private val project: Project,
    private val readConnection: () -> ApiResult<OpenCodeConnection?>,
) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var requestJob: Job? = null
    private var session: SessionListItem? = null
    private var diffs = emptyMap<String, InlineFileDiff>()
    private val markup = mutableMapOf<Editor, Disposable>()
    private val renderJobs = mutableMapOf<Editor, Job>()
    private val dismissedDeletions = mutableSetOf<Pair<String, Int>>()
    private val turnAnchors = mutableMapOf<Pair<String, String>, SessionTurnAnchor>()

    init {
        val factory = EditorFactory.getInstance()
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            EditorColorsManager.TOPIC,
            EditorColorsListener { scope.launch { factory.allEditors.forEach(::render) } },
        )
        factory.addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorCreated(event: EditorFactoryEvent) {
                scope.launch { render(event.editor) }
            }

            override fun editorReleased(event: EditorFactoryEvent) {
                renderJobs.remove(event.editor)?.cancel()
                markup.remove(event.editor)?.let(Disposer::dispose)
            }
        }, this)
        factory.eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.path !in diffs) return
                scope.launch {
                    factory.getEditors(event.document, project).forEach(::render)
                }
            }
        }, this)
        project.messageBus.connect(this).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { old, new ->
                if (old.serverEnvironmentVariables != new.serverEnvironmentVariables) {
                    turnAnchors.clear()
                    selectSession(null)
                } else if (old.inlineDiffEnabled != new.inlineDiffEnabled) refresh()
            },
        )
    }

    fun selectSession(selected: SessionListItem?) {
        requestJob?.cancel()
        session = selected
        dismissedDeletions.clear()
        clear()
    }

    fun refresh() {
        requestJob?.cancel()
        val selected = session ?: return
        if (!scope.isActive || project.isDisposed || !OpenCodeSettings.getInstance(project).inlineDiffEnabled) {
            clear()
            return
        }

        val key = selected.id to selected.directory
        val cached = turnAnchors[key]
        requestJob = scope.launch {
            val result = runInterruptible(Dispatchers.IO) {
                // Native patch paths are Git-root relative, even when the session directory is a subdirectory.
                val root = generateSequence(Path.of(selected.directory)) { it.parent }
                    .firstOrNull { Files.exists(it.resolve(".git")) }
                    ?: return@runInterruptible ApiResult.Success(null to emptyMap<String, InlineFileDiff>())
                val connection = when (val result = readConnection()) {
                    is ApiResult.Failure -> return@runInterruptible result
                    is ApiResult.Success -> result.value
                } ?: return@runInterruptible ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                if (!FileUtil.pathsEqual(selected.directory, connection.directory)) {
                    return@runInterruptible ApiResult.Success(null to emptyMap<String, InlineFileDiff>())
                }

                val turn = when (val result = SessionApiClient().fetchLatestEditingTurn(connection, selected.id, cached)) {
                    is ApiResult.Failure -> return@runInterruptible result
                    is ApiResult.Success -> result.value
                }

                val updated = turn.changes.mapNotNull { change ->
                    val relative = Path.of(change.file)
                    val path = root.resolve(relative).normalize()
                    if (relative.isAbsolute || !path.startsWith(root)) return@mapNotNull null
                    val diff = InlineFileDiff.from(change) ?: return@mapNotNull null
                    val file = LocalFileSystem.getInstance().findFileByNioFile(path)
                    (file?.path ?: FileUtil.toSystemIndependentName(path.toString())) to diff
                }.toMap()
                ApiResult.Success(turn.anchor to updated)
            }
            if (project.isDisposed) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val (anchor, updated) = result.value
                    val editingTurnChanged = turnAnchors[key]?.editingMessageId != anchor?.editingMessageId
                    if (editingTurnChanged) dismissedDeletions.clear()
                    if (anchor == null) turnAnchors.remove(key) else turnAnchors[key] = anchor
                    val previous = diffs
                    dismissedDeletions.removeAll { (path, _) -> previous[path] != updated[path] }
                    diffs = updated
                    EditorFactory.getInstance().allEditors.forEach { editor ->
                        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return@forEach
                        if (editingTurnChanged || previous[file.path] != diffs[file.path]) render(editor)
                    }
                }

                is ApiResult.Failure -> {
                    clear()
                    if (!result.error.isCrossLocationDiff()) {
                        logger<SessionInlineDiff>().warn("Latest-turn inline diffs are unavailable")
                    }
                }
            }
        }
    }

    suspend fun awaitRefresh() {
        requestJob?.join()
        withContext(Dispatchers.EDT) { renderJobs.values.toList() }.forEach { it.join() }
    }

    private fun render(editor: Editor) {
        if (editor.isDisposed || editor.project != project || editor.isViewer || editor.editorKind != EditorKind.MAIN_EDITOR) return
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        renderJobs.remove(editor)?.cancel()
        val diff = diffs[file.path]
        if (diff == null) {
            markup.remove(editor)?.let(Disposer::dispose)
            return
        }
        val current = editor.document.text
        val stamp = editor.document.modificationStamp
        renderJobs[editor] = scope.launch {
            val review = withContext(Dispatchers.Default) { diff.mapTo(current) }
            if (editor.isDisposed || editor.document.modificationStamp != stamp) return@launch
            // Publish together, keeping the previous review visible while comparison runs.
            editor.inlayModel.execute(true) {
                markup.remove(editor)?.let(Disposer::dispose)
                if (review == null) return@execute
                val owner = Disposer.newDisposable("OpenCode latest-turn markup")
                markup[editor] = owner
                for (range in review.additions) {
                    val highlighters = DiffDrawUtil.createInlineHighlighter(
                        editor,
                        range.startOffset,
                        range.endOffset,
                        TextDiffType.INSERTED
                    )
                    highlighters.forEach { it.errorStripeTooltip = "OpenCode — Latest turn" }
                    Disposer.register(owner) { highlighters.forEach { it.dispose() } }
                }
                for ((index, hunk) in review.deletions.withIndex()) {
                    val key = file.path to index
                    if (key in dismissedDeletions) continue
                    addDeletedLines(editor, hunk, owner) {
                        if (diffs[file.path] == diff) {
                            dismissedDeletions.add(key)
                            EditorFactory.getInstance().getEditors(editor.document, project).forEach(::render)
                        }
                    }
                }
            }
        }
    }

    private fun clear() {
        renderJobs.values.forEach { it.cancel() }
        renderJobs.clear()
        diffs = emptyMap()
        markup.values.toList().forEach(Disposer::dispose)
        markup.clear()
    }

    override fun dispose() {
        scope.cancel()
        turnAnchors.clear()
        clear()
    }
}

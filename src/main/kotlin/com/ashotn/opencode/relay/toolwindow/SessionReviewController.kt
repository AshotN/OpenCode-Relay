package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.session.isCrossLocationDiff
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.util.getStringOrNull
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

internal class SessionReviewController(
    private val project: Project,
    private val filesPanel: SessionFilesPanel,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val inlineDiff = SessionInlineDiff(project, readConnection)
    private val api = SessionApiClient()
    private val requestJobs = mutableMapOf<SessionDiffContext, Job>()
    private val pendingContexts = mutableSetOf<SessionDiffContext>()
    private var pendingInline = false
    private var eventJob: Job? = null
    private var liveRefreshJob: Job? = null
    private var session: SessionListItem? = null

    init {
        Disposer.register(this, inlineDiff)
        filesPanel.onRefreshRequested = ::refresh
        filesPanel.onScopeChanged = {
            updateReviewContexts()
            refreshFiles(reviewContexts().filterKeys { it == selectedContext() })
        }
        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileClosed(
                    source: FileEditorManager,
                    file: VirtualFile
                ) {
                    if (filesPanel.owns(file)) {
                        updateReviewContexts()
                    }
                }
            })
    }

    fun selectSession(selected: SessionListItem?) {
        if (session?.id == selected?.id && session?.directory == selected?.directory) return

        session = selected
        pendingInline = false
        filesPanel.selectSession(selected)
        inlineDiff.selectSession(selected)
        updateReviewContexts()
        if (selected != null) refresh()
    }

    private fun refresh() {
        refreshFiles(reviewContexts().filterKeys { it.sessionId == session?.id })
        inlineDiff.refresh()
    }

    private fun selectedContext() = session?.let { SessionDiffContext(it.id, filesPanel.changeScope) }

    private fun reviewContexts() = buildMap {
        filesPanel.openDiffFiles().filter { it.live }.forEach { put(it.context, it.session) }
        session?.let { put(SessionDiffContext(it.id, filesPanel.changeScope), it) }
    }

    private fun updateReviewContexts() {
        val needed = reviewContexts().keys
        requestJobs.keys.filter { it !in needed }.forEach { requestJobs.remove(it)?.cancel() }
        pendingContexts.retainAll(needed)
        if (needed.isEmpty()) {
            eventJob?.cancel()
            eventJob = null
            liveRefreshJob?.cancel()
            liveRefreshJob = null
            pendingInline = false
        } else if (eventJob == null && !project.isDisposed && scope.isActive) {
            eventJob = startEventListener()
        }
    }

    fun reset() {
        requestJobs.values.toList().forEach { it.cancel() }
        liveRefreshJob?.cancel()
        filesPanel.closeDiffs()
        selectSession(null)
        updateReviewContexts()
    }

    private fun refreshFiles(contexts: Map<SessionDiffContext, SessionListItem>) {
        if (project.isDisposed || !scope.isActive) return
        for ((context, selected) in contexts) {
            requestJobs.remove(context)?.cancel()
            pendingContexts.remove(context)
            if (context == selectedContext()) filesPanel.showLoading()
            requestJobs[context] = scope.launch {
                try {
                    val result = runInterruptible(Dispatchers.IO) {
                        readConnection().flatMap { connection ->
                            if (connection == null) ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                            else api.fetchSessionChanges(connection, selected.id, context.scope)
                        }
                    }
                    if (project.isDisposed) return@launch

                    when (result) {
                        is ApiResult.Success -> {
                            if (context == selectedContext()) filesPanel.showChanges(result.value)
                            filesPanel.updateDiffs(selected, context, result.value)
                        }

                        is ApiResult.Failure -> {
                            val crossesLocation = result.error.isCrossLocationDiff()
                            val message = when (val error = result.error) {
                                is ApiError.HttpError -> if (crossesLocation) {
                                    "This change range spans a directory move. OpenCode can't compare it."
                                } else "Changes refresh failed (HTTP ${error.statusCode})."
                                is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                                is ApiError.ParseError -> "Changes refresh failed: invalid native response."
                            }
                            filesPanel.openDiffFiles().filter { it.live && it.context == context }
                                .forEach { it.unavailable(project, message) }
                            if (context == selectedContext()) {
                                filesPanel.showUnavailable(if (crossesLocation) message else null)
                                if (!crossesLocation) {
                                    project.showNotification("Failed to refresh files", message, NotificationType.ERROR)
                                }
                            }
                        }
                    }
                } finally {
                    if (requestJobs[context] === currentCoroutineContext().job) requestJobs.remove(context)
                }
            }
        }
    }

    private fun scheduleLiveRefresh() {
        if (liveRefreshJob?.isActive == true) return
        liveRefreshJob = scope.launch {
            delay(250.milliseconds)
            filesPanel.awaitDiff()
            inlineDiff.awaitRefresh()
            val contexts = reviewContexts().filterKeys { it in pendingContexts }
            val refreshInline = pendingInline
            pendingInline = false
            liveRefreshJob = null
            refreshFiles(contexts)
            if (refreshInline) inlineDiff.refresh()
        }
    }

    // Subscribe before the caller fetches; filter streaming events off the UI thread.
    private fun startEventListener() = scope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        events
            .filter(::isReviewEvent)
            .collect { event ->
                withContext(Dispatchers.EDT) {
                    if (event.type == "server.connected") {
                        refreshFiles(reviewContexts())
                        if (session != null) inlineDiff.refresh()
                        return@withContext
                    }

                    val sessionId = event.data.getStringOrNull("sessionID") ?: return@withContext
                    var affected = reviewContexts().filter { (context, selected) ->
                        sessionId == context.sessionId &&
                                (event.type == "session.moved" || event.directory == null || event.isForDirectory(
                                    selected.directory
                                ))
                    }
                    if (affected.isEmpty()) return@withContext

                    if (event.type == "session.moved") {
                        val directory = event.movedDirectory ?: return@withContext
                        affected.keys.forEach { requestJobs.remove(it)?.cancel() }
                        filesPanel.sessionMoved(sessionId, directory)
                        affected = affected.mapValues { (_, selected) -> selected.copy(directory = directory) }
                        affected[selectedContext()]?.let {
                            session = it
                            filesPanel.selectSession(it)
                            inlineDiff.selectSession(it)
                        }
                        updateReviewContexts()
                        affected = reviewContexts().filterKeys { it in affected }
                    }

                    if (event.type == "session.deleted") {
                        filesPanel.sessionDeleted(sessionId)
                        if (session?.id == sessionId) selectSession(null)
                        updateReviewContexts()
                        return@withContext
                    }

                    affected.keys.forEach { requestJobs.remove(it)?.cancel() }
                    pendingContexts.addAll(affected.keys)
                    val selectedAffected = selectedContext() in affected
                    if (event.type == "session.step.started") return@withContext

                    if (isLiveReviewRefresh(event)) {
                        pendingInline = pendingInline || selectedAffected
                        scheduleLiveRefresh()
                    } else {
                        refreshFiles(affected)
                        if (selectedAffected) inlineDiff.refresh()
                    }
                }
            }
    }

    private fun isReviewEvent(event: OpenCodeEvent): Boolean = when (event.type) {
        "server.connected", "session.execution.succeeded", "session.execution.failed", "session.step.started",
        "session.revert.staged", "session.revert.cleared", "session.revert.committed", "session.moved",
        "session.deleted" -> true
        // Native resumes the same turn after shutdown rather than recording an idle boundary.
        "session.execution.interrupted" -> event.data.getStringOrNull("reason") != "shutdown"
        else -> isLiveReviewRefresh(event)
    }

    private fun isLiveReviewRefresh(event: OpenCodeEvent): Boolean = when (event.type) {
        "session.tool.success", "session.tool.failed", "session.step.ended", "session.step.failed" -> true
        else -> false
    }

    override fun dispose() {
        scope.cancel()
    }
}

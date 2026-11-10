package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionApiClient
import com.ashotn.opencode.relay.api.session.SessionChangeScope
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.session.snapshotFilePaths
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.util.getStringOrNull
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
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
    private var requestJob: Job? = null
    private var eventJob: Job? = null
    private var liveRefreshJob: Job? = null
    private var session: SessionListItem? = null
    // shortcut: selected-session metadata cache; remove when native can filter the whole-session diff itself.
    private val stepFiles = mutableMapOf<String, Set<String>?>()
    private var stepFilesLoaded = false
    private var reviewRevision = 0L

    init {
        Disposer.register(this, inlineDiff)
        filesPanel.onRefreshRequested = {
            invalidateChangedFiles()
            refresh()
        }
        filesPanel.onScopeChanged = ::refreshFiles
    }

    fun selectSession(selected: SessionListItem?) {
        if (session?.id == selected?.id && session?.directory == selected?.directory) return

        session = selected
        invalidateChangedFiles()
        liveRefreshJob?.cancel()
        liveRefreshJob = null
        filesPanel.selectSession(selected)
        inlineDiff.selectSession(selected)
        if (selected == null) {
            eventJob?.cancel()
            eventJob = null
        } else if (eventJob == null && !project.isDisposed && scope.isActive) {
            startEventListener()
        } else {
            refresh()
        }
    }

    private fun refresh() {
        liveRefreshJob?.cancel()
        liveRefreshJob = null
        refreshFiles()
        inlineDiff.refresh()
    }

    private fun refreshFiles() {
        requestJob?.cancel()
        val selected = session ?: return
        if (project.isDisposed || !scope.isActive) return

        filesPanel.showLoading()
        val selectedScope = filesPanel.changeScope
        val loadFiles = selectedScope == SessionChangeScope.WHOLE_SESSION && !stepFilesLoaded
        requestJob = scope.launch {
            val result = runInterruptible(Dispatchers.IO) {
                readConnection().flatMap { connection ->
                    if (connection == null) ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                    else if (loadFiles) api.fetchSessionChangedFiles(connection, selected.id).map { connection to it }
                    else ApiResult.Success(connection to null)
                }
            }.flatMap { (connection, history) ->
                if (history != null) {
                    // Events received during hydration supersede the HTTP snapshot, including unfinished steps.
                    val updated = history + stepFiles
                    stepFiles.clear()
                    stepFiles.putAll(updated)
                    stepFilesLoaded = true
                }
                val revision = reviewRevision
                val metadata = if (selectedScope == SessionChangeScope.WHOLE_SESSION) stepFiles.values.toList() else null
                // Hydrate before capturing the net patch; history pagination can outlast several edits.
                runInterruptible(Dispatchers.IO) {
                    api.fetchSessionChanges(connection, selected.id, selectedScope).map { changes ->
                        val paths = metadata?.takeIf { files -> files.none { it == null } }
                            ?.filterNotNull()?.flatten()?.toSet()
                        (if (paths == null) changes else changes.filter { it.file in paths }) to revision
                    }
                }
            }
            if (project.isDisposed) return@launch

            when (result) {
                is ApiResult.Success -> {
                    val (changes, revision) = result.value
                    if (revision != reviewRevision) {
                        // A live event already made this response obsolete; coalesce one current read instead.
                        scheduleLiveRefresh()
                        return@launch
                    }
                    filesPanel.showChanges(changes)
                }

                is ApiResult.Failure -> {
                    filesPanel.showUnavailable()
                    val message = when (val error = result.error) {
                        is ApiError.HttpError -> "Changes refresh failed (HTTP ${error.statusCode})."
                        is ApiError.NetworkError -> "Native service unavailable. Use Refresh to retry."
                        is ApiError.ParseError -> "Changes refresh failed: invalid native response."
                    }
                    project.showNotification("Failed to refresh files", message, NotificationType.ERROR)
                }
            }
        }
    }

    private fun invalidateChangedFiles() {
        requestJob?.cancel()
        stepFiles.clear()
        stepFilesLoaded = false
    }

    fun recordStep(event: OpenCodeEvent) {
        reviewRevision++
        val id = event.data.getStringOrNull("assistantMessageID")?.takeIf { it.isNotBlank() }
        if (id == null) {
            invalidateChangedFiles()
            return
        }
        try {
            stepFiles[id] = if (event.type == "session.step.started") null
            else event.data.get("files").snapshotFilePaths()
        } catch (_: RuntimeException) {
            // A fresh metadata read reports malformed native data through the normal API failure path.
            invalidateChangedFiles()
        }
    }

    private fun scheduleLiveRefresh() {
        if (liveRefreshJob?.isActive == true) return
        liveRefreshJob = scope.launch {
            delay(250.milliseconds)
            requestJob?.join()
            filesPanel.awaitDiff()
            inlineDiff.awaitRefresh()
            liveRefreshJob = null
            refresh()
        }
    }

    private fun startEventListener() {
        eventJob = scope.launch {
            events
                // Subscribe before the initial read so completion events cannot fall into a gap.
                .onSubscription { withContext(Dispatchers.EDT) { refresh() } }
                .filter(::isReviewEvent)
                .flowOn(Dispatchers.Default)
                .collect { event ->
                    val current = session ?: return@collect
                    if (event.type == "server.connected") {
                        invalidateChangedFiles()
                        refresh()
                        return@collect
                    }

                    if (event.data.getStringOrNull("sessionID") != current.id) return@collect
                    if (event.type != "session.moved" && event.directory != null && event.directory != current.directory) return@collect

                    if (event.type == "session.deleted") {
                        selectSession(null)
                        return@collect
                    }

                    when (event.type) {
                        "session.step.started", "session.step.ended", "session.step.failed" -> recordStep(event)
                        "session.revert.staged", "session.revert.cleared", "session.revert.committed",
                        "session.moved" -> invalidateChangedFiles()
                        else -> reviewRevision++
                    }
                    if (event.type == "session.step.started") return@collect

                    if (isLiveReviewRefresh(event)) scheduleLiveRefresh()
                    else refresh()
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
        invalidateChangedFiles()
    }
}

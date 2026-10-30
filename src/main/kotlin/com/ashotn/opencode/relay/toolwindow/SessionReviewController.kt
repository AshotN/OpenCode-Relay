package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.session.SessionListItem
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.util.getStringOrNull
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
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

internal class SessionReviewController(
    private val project: Project,
    private val filesPanel: SessionFilesPanel,
    readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val inlineDiff = SessionInlineDiff(project, readConnection)
    private var eventJob: Job? = null
    private var liveRefreshJob: Job? = null
    private var session: SessionListItem? = null

    init {
        Disposer.register(this, inlineDiff)
        filesPanel.onRefreshRequested = ::refresh
    }

    fun selectSession(selected: SessionListItem?) {
        if (session?.id == selected?.id && session?.directory == selected?.directory) return

        session = selected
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
        filesPanel.refresh()
        inlineDiff.refresh()
    }

    private fun scheduleLiveRefresh() {
        if (liveRefreshJob?.isActive == true) return
        liveRefreshJob = scope.launch {
            delay(250.milliseconds)
            filesPanel.awaitRefresh()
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
                .filter(::isReviewRefresh)
                .flowOn(Dispatchers.Default)
                .collect { event ->
                    val current = session ?: return@collect
                    if (event.type == "server.connected") {
                        refresh()
                        return@collect
                    }

                    if (event.data.getStringOrNull("sessionID") != current.id) return@collect
                    if (event.directory != null && event.directory != current.directory) return@collect

                    if (isLiveReviewRefresh(event)) scheduleLiveRefresh()
                    else refresh()
                }
        }
    }

    private fun isReviewRefresh(event: OpenCodeEvent): Boolean = when (event.type) {
        "server.connected", "session.execution.succeeded", "session.execution.failed" -> true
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

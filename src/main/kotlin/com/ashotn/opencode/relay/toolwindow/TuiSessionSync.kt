package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.OpenCodeRelayPromptPlugin
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.api.tui.RelayContextClient
import com.ashotn.opencode.relay.api.tui.TuiSessionBridge
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.tui.TuiSessionPlugin
import com.ashotn.opencode.relay.util.showNotification
import com.ashotn.opencode.relay.toolwindow.GitAvailabilityBanner.Status
import com.google.gson.JsonObject
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.nio.file.Path
import java.nio.file.Files

internal class TuiSessionSync(
    private val project: Project,
    private val sessions: SessionsPanel,
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
    private val gitBanner: GitAvailabilityBanner = GitAvailabilityBanner(),
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var bridge: TuiSessionBridge? = null
    private var guidanceJob: Job? = null
    private var gitCheckJob: Job? = null
    private var gitRefreshRequired = false
    private var gitReloadInProgress = false
    private var launch = Any()

    internal var confirmGitRefresh: () -> Boolean = {
        Messages.showYesNoDialog(
            project,
            "Git is now initialized for this project. Refresh OpenCode to enable change tracking, diffs, and undo for new edits.\n\n" +
                "This may also affect OpenCode in other IDE windows or OpenCode Desktop using the same background service. " +
                "Pending questions and permission requests will be cancelled.\n\n" +
                "Your files and conversations won't be deleted. The service will keep running.",
            "Refresh OpenCode?",
            "Refresh OpenCode",
            "Cancel",
            Messages.getWarningIcon(),
        ) == Messages.YES
    }

    init {
        gitBanner.onCheckAgain = { refreshGitStatus(userRequested = true) }
        sessions.onSessionChosen = { selected ->
            if (selected == null) {
                bridge?.discardPendingSelections()
            } else if (bridge?.selectSession(selected.id) == false) {
                project.showNotification(
                    "Session selected locally",
                    "The embedded TUI session bridge is not connected. Its session has not switched.",
                    NotificationType.WARNING,
                )
            }
        }
    }

    suspend fun prepare(executablePath: String, environment: Map<String, String>): Map<String, String> {
        val generation = launch
        val projectDirectory = Path.of(requireNotNull(project.basePath))
        return try {
            guidanceJob?.cancelAndJoin()
            guidanceJob = null
            gitCheckJob?.cancelAndJoin()
            gitCheckJob = null
            gitBanner.showStatus(null)
            val settings = OpenCodeSettings.getInstance(project)
            if (!settings.relayCompanionEnabled) {
                stop()
                setGuidance(null)
                return emptyMap()
            }
            val guidance = if (settings.relayPromptEnabled) OpenCodeRelayPromptPlugin.ideGuidance() else null
            val preparedBridge = TuiSessionBridge(scope) { selection ->
                scope.launch {
                    val sessionId = selection.sessionId
                    if (launch === generation && !project.isDisposed && bridge?.isCurrent(selection) == true) {
                        sessions.handleTuiSessionChanged(sessionId)
                    }
                }
            }
            bridge = preparedBridge
            guidanceJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                events.collect { event ->
                    if (event.type == "server.connected" ||
                        event.type == "plugin.updated" && event.isForDirectory(projectDirectory.toString())
                    ) {
                        setGuidance(guidance)
                        refreshGitStatus()
                    }
                }
            }
            runInterruptible(Dispatchers.IO) {
                TuiSessionPlugin.install(OpenCodeProcessEnvironment.tuiConfigDirectory(executablePath, environment))
            }
            refreshGitStatus()
            preparedBridge.environment + ("RELAY_IDE_CONTEXT" to JsonObject().apply {
                addProperty("directory", projectDirectory.toString())
                addProperty("guidance", guidance)
            }.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            guidanceJob?.cancelAndJoin()
            guidanceJob = null
            gitCheckJob?.cancelAndJoin()
            gitCheckJob = null
            gitBanner.showStatus(null)
            stop()
            project.showNotification(
                "Relay companion unavailable",
                "Unable to prepare the bundled Relay companion. The terminal can still be used independently.",
                NotificationType.ERROR,
            )
            emptyMap()
        }
    }

    private fun refreshGitStatus(userRequested: Boolean = false) {
        if (gitReloadInProgress) return
        gitCheckJob?.cancel()
        gitBanner.setChecking(true)
        gitCheckJob = scope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    readConnection().flatMap { connection ->
                        connection?.let {
                            RelayContextClient().checkGit(it).map { available ->
                                when {
                                    !available -> Status.GIT_UNAVAILABLE
                                    generateSequence(Path.of(requireNotNull(project.basePath))) { it.parent }
                                        .none { Files.exists(it.resolve(".git")) } -> Status.NO_REPOSITORY
                                    else -> Status.READY
                                }
                            }
                        } ?: ApiResult.Success(null)
                    }
                }
                if (project.isDisposed) return@launch
                // A failed check is unknown, not evidence that Git is missing.
                var status = (result as? ApiResult.Success)?.value
                if (status == Status.NO_REPOSITORY) gitRefreshRequired = true
                if (status == Status.READY && gitRefreshRequired) status = Status.REFRESH_REQUIRED
                gitBanner.showStatus(status)
                if (userRequested && status == Status.REFRESH_REQUIRED && confirmGitRefresh()) {
                    gitReloadInProgress = true
                    val reload = try {
                        runInterruptible(Dispatchers.IO) {
                            readConnection().flatMap { connection ->
                                connection?.let { RelayContextClient().reloadLocations(it) }
                                    ?: ApiResult.Failure(ApiError.NetworkError("Native service unavailable"))
                            }
                        }
                    } finally {
                        gitReloadInProgress = false
                    }
                    if (project.isDisposed) return@launch
                    if (reload is ApiResult.Success) {
                        gitRefreshRequired = false
                        gitBanner.showStatus(Status.READY)
                    } else {
                        project.showNotification(
                            "Could not refresh OpenCode",
                            "Git is initialized, but OpenCode could not refresh its Git support. Click Check again to retry.",
                            NotificationType.ERROR,
                        )
                    }
                }
            } finally {
                if (!project.isDisposed) gitBanner.setChecking(false)
            }
        }
    }

    private suspend fun setGuidance(guidance: String?) {
        val result = runInterruptible(Dispatchers.IO) {
            readConnection().flatMap { connection ->
                connection?.let { RelayContextClient().setGuidance(it, guidance) } ?: ApiResult.Success(Unit)
            }
        }
        if (result is ApiResult.Failure && !project.isDisposed) {
            project.showNotification(
                "Relay prompt context unavailable",
                "Unable to update the project's Relay prompt context on the native server.",
                NotificationType.ERROR,
            )
        }
    }

    fun stop() {
        launch = Any()
        bridge?.close()
        bridge = null
        sessions.cancelPendingSelection()
    }

    override fun dispose() {
        gitBanner.onCheckAgain = null
        stop()
        gitBanner.showStatus(null)
        scope.cancel()
    }
}

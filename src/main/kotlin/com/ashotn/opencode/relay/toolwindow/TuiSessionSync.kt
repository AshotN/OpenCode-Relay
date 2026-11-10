package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.OpenCodeRelayPromptPlugin
import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.flatMap
import com.ashotn.opencode.relay.api.tui.RelayContextClient
import com.ashotn.opencode.relay.api.tui.TuiSessionBridge
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.tui.TuiSessionPlugin
import com.ashotn.opencode.relay.util.showNotification
import com.google.gson.JsonObject
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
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
    private var launch = Any()

    init {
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
                runInterruptible(Dispatchers.IO) {
                    TuiSessionPlugin.uninstall(projectDirectory.resolve(".opencode"))
                    TuiSessionPlugin.uninstall(OpenCodeProcessEnvironment.tuiConfigDirectory(executablePath, environment))
                }
                return emptyMap()
            }
            val guidance = if (settings.relayPromptEnabled) OpenCodeRelayPromptPlugin.ideGuidance() else null
            runInterruptible(Dispatchers.IO) {
                TuiSessionPlugin.uninstall(OpenCodeProcessEnvironment.tuiConfigDirectory(executablePath, environment))
            }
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
                        event.type == "plugin.updated" && event.directory == projectDirectory.toString()
                    ) {
                        setGuidance(guidance)
                        refreshGitStatus()
                    }
                }
            }
            runInterruptible(Dispatchers.IO) { TuiSessionPlugin.install(projectDirectory) }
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
            // Release an already-loaded gate before removing its discoverable entry points.
            setGuidance(null)
            runInterruptible(Dispatchers.IO) { TuiSessionPlugin.uninstall(projectDirectory.resolve(".opencode")) }
            emptyMap()
        }
    }

    private fun refreshGitStatus() {
        gitCheckJob?.cancel()
        gitCheckJob = scope.launch {
            val result = runInterruptible(Dispatchers.IO) {
                readConnection().flatMap { connection ->
                    connection?.let { RelayContextClient().checkGit(it) } ?: ApiResult.Success(null)
                }
            }
            // A failed RPC leaves Git availability unknown; it is not evidence that Git is missing.
            if (!project.isDisposed) gitBanner.showStatus((result as? ApiResult.Success)?.value)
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
        stop()
        gitBanner.showStatus(null)
        scope.cancel()
    }
}

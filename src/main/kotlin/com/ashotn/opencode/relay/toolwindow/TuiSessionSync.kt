package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.OpenCodeRelayPromptPlugin
import com.ashotn.opencode.relay.api.tui.TuiSessionBridge
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.tui.TuiSessionPlugin
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal class TuiSessionSync(private val project: Project, private val sessions: SessionsPanel) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var bridge: TuiSessionBridge? = null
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
        return try {
            val guidance = if (OpenCodeSettings.getInstance(project).relayCompanionEnabled) {
                OpenCodeRelayPromptPlugin.ideGuidance()
            } else null
            val projectDirectory = requireNotNull(project.basePath)
            runInterruptible(Dispatchers.IO) {
                TuiSessionPlugin.install(
                    OpenCodeProcessEnvironment.tuiConfigDirectory(executablePath, environment),
                    projectDirectory, guidance,
                )
            }
            if (guidance == null) return emptyMap()
            val preparedBridge = TuiSessionBridge(scope) { selection ->
                scope.launch {
                    val sessionId = selection.sessionId
                    if (launch === generation && !project.isDisposed && bridge?.isCurrent(selection) == true) {
                        sessions.handleTuiSessionChanged(sessionId)
                    }
                }
            }
            bridge = preparedBridge
            preparedBridge.environment
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            bridge?.close()
            bridge = null
            project.showNotification(
                "Relay companion unavailable",
                "Unable to prepare the bundled Relay companion. The terminal can still be used independently.",
                NotificationType.ERROR,
            )
            emptyMap()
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
        scope.cancel()
    }
}

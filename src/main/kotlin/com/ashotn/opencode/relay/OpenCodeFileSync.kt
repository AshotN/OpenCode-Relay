package com.ashotn.opencode.relay

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

internal class OpenCodeFileSync(
    project: Project,
    private val events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
    private val directory: String = checkNotNull(project.basePath),
) : Disposable {
    private val log = logger<OpenCodeFileSync>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var eventJob = startListening()

    init {
        project.messageBus.connect(this).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { old, new ->
                if (old.serverEnvironmentVariables != new.serverEnvironmentVariables) {
                    eventJob.cancel()
                    eventJob = startListening()
                }
            },
        )
    }

    @OptIn(FlowPreview::class)
    private fun startListening() = scope.launch {
        events
            .onSubscription { refresh("subscription") }
            .filter(::isRefreshHint)
            .flowOn(Dispatchers.Default)
            .debounce(150.milliseconds)
            .conflate()
            .collect { refresh(it.type) }
    }

    private fun isRefreshHint(event: OpenCodeEvent): Boolean {
        if (event.type == "server.connected") return true
        if (!event.isForDirectory(directory)) return false
        return when (event.type) {
            "session.tool.success", "session.tool.failed", "session.step.ended", "session.step.failed",
            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted",
            "session.shell.ended", "session.revert.staged", "session.revert.cleared", "session.revert.committed",
            "filesystem.changed" -> true
            else -> false
        }
    }

    private suspend fun refresh(trigger: String) = runInterruptible(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        // shortcut: refresh the project tree; target paths when native V2 provides a complete file-edit feed.
        LocalFileSystem.getInstance().refreshNioFiles(listOf(Path.of(directory)), false, true, null)
        val durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        log.info("VFS refresh completed: trigger=$trigger durationMs=$durationMs directory=$directory")
    }

    override fun dispose() {
        scope.cancel()
    }
}

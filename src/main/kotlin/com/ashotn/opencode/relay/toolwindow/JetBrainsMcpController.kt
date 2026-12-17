package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.event.OpenCodeEvent
import com.ashotn.opencode.relay.api.event.OpenCodeEventService
import com.ashotn.opencode.relay.api.mcp.JetBrainsMcpClient
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.util.JetBrainsMcpDetector
import com.ashotn.opencode.relay.util.JetBrainsMcpStatus
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal class JetBrainsMcpController(
    private val project: Project,
    private val banner: JetBrainsMcpBanner,
    events: SharedFlow<OpenCodeEvent> = project.service<OpenCodeEventService>().events,
    private val readConnection: () -> ApiResult<OpenCodeConnection?> = { ManagedServiceClient().readConnection(project) },
    private val detect: () -> JetBrainsMcpStatus = JetBrainsMcpDetector::status,
) : Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val resetConnection = AtomicBoolean()
    private val client = JetBrainsMcpClient(scope, ::refresh)

    init {
        banner.onRetryRequested = ::refresh
        project.messageBus.connect(this).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { old, new ->
                if (old.serverEnvironmentVariables != new.serverEnvironmentVariables) resetConnection.set(true)
                refresh()
            },
        )
        scope.launch {
            events.collect { event ->
                if (event.type == "server.connected" || event.isForDirectory(project.basePath) &&
                    event.type in setOf("plugin.updated", "config.updated", "location.shutdown")
                ) refresh()
            }
        }
        scope.launch { processRefreshes() }
        refresh()
    }

    fun refresh() {
        refreshes.trySend(Unit)
    }

    private suspend fun processRefreshes() {
        try {
            refreshes.consumeEach {
                banner.cancelPendingWarning()
                banner.showStatus(checkConnection())
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                client.clear()
            }
        }
    }

    private suspend fun checkConnection(): String? {
        val result = try {
            withContext(Dispatchers.IO) {
                if (resetConnection.getAndSet(false)) client.clear()

                val enabled = OpenCodeSettings.getInstance(project).autoConnectJetBrainsMcp
                if (!enabled) {
                    client.clear()
                    return@withContext ApiResult.Success(null)
                }

                when (val connection = runInterruptible { readConnection() }) {
                    is ApiResult.Success -> client.sync(connection.value, detect(), enabled = true)
                    is ApiResult.Failure -> connection
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return "Unable to automatically connect JetBrains MCP. Check settings and retry."
        }

        return when (result) {
            is ApiResult.Success -> result.value
            is ApiResult.Failure -> {
                if ((result.error as? ApiError.NetworkError)?.cause is TimeoutCancellationException) {
                    "JetBrains MCP connection timed out. Check MCP Server settings and retry."
                } else {
                    "Unable to update JetBrains MCP on OpenCode. Retry when the local service is available."
                }
            }
        }
    }

    override fun dispose() {
        banner.onRetryRequested = null
        scope.cancel()
    }
}

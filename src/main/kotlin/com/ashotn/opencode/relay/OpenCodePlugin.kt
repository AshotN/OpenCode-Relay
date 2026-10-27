package com.ashotn.opencode.relay

import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.processEnvironmentVariables
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import java.util.concurrent.CopyOnWriteArrayList

@Service(Service.Level.PROJECT)
class OpenCodePlugin(private val project: Project) : Disposable {

    @Volatile
    private var disposed = false

    private fun isInactive(): Boolean = disposed || project.isDisposed

    // --- Listeners ---

    private val listeners = CopyOnWriteArrayList<ServerStateListener>()

    fun addListener(listener: ServerStateListener) = listeners.add(listener)
    fun removeListener(listener: ServerStateListener) = listeners.remove(listener)

    // shortcut: V1 actions stay disconnected until their V2 API replacements are implemented.
    val serverState: ServerState = ServerState.STOPPED

    // --- Resolved executable info ---

    @Volatile
    var executableResolutionState: OpenCodeExecutableResolutionState = OpenCodeExecutableResolutionState.Resolving
        private set

    val openCodeInfo: OpenCodeInfo?
        get() = (executableResolutionState as? OpenCodeExecutableResolutionState.Resolved)?.info

    /**
     * Runs [OpenCodeChecker.findExecutable] using the current settings path,
     * stores the result in [executableResolutionState], and publishes the change on the
     * project message bus via [OpenCodeInfoChangedListener.TOPIC].
     *
     * Safe to call from any thread; expensive resolution work is moved off the EDT,
     * while topic publication still happens on the EDT.
     */
    fun resolveExecutable(onResolved: ((OpenCodeExecutableResolutionState) -> Unit)? = null) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            application.executeOnPooledThread {
                resolveExecutableAndNotify(onResolved)
            }
            return
        }

        resolveExecutableAndNotify(onResolved)
    }

    private fun resolveExecutableAndNotify(onResolved: ((OpenCodeExecutableResolutionState) -> Unit)?) {
        if (isInactive()) return
        val state = resolveExecutableState()
        publishExecutableResolution(state)
        if (!isInactive()) {
            onResolved?.invoke(state)
        }
    }

    fun setExecutableResolutionState(state: OpenCodeExecutableResolutionState) {
        publishExecutableResolution(state)
    }

    private fun resolveExecutableState(): OpenCodeExecutableResolutionState {
        val settings = OpenCodeSettings.getInstance(project)
        val userPath = settings.executablePath.takeIf { it.isNotBlank() }
        val info = OpenCodeChecker.findExecutable(userPath, settings.processEnvironmentVariables())
        return info?.let(OpenCodeExecutableResolutionState::Resolved) ?: OpenCodeExecutableResolutionState.NotFound
    }

    private fun publishExecutableResolution(state: OpenCodeExecutableResolutionState) {
        if (isInactive() || state == executableResolutionState) return

        executableResolutionState = state
        val info = (state as? OpenCodeExecutableResolutionState.Resolved)?.info
        ApplicationManager.getApplication().invokeLater {
            if (!isInactive()) {
                project.messageBus.syncPublisher(OpenCodeInfoChangedListener.TOPIC)
                    .onOpenCodeInfoChanged(info)
            }
        }
    }

    fun reportAuthenticationRequired() {
        log.warn("A disconnected V1 API client reported an authentication failure")
    }

    // --- Disposable ---

    override fun dispose() {
        disposed = true
        listeners.clear()
    }

    companion object {
        private val log = logger<OpenCodePlugin>()

        fun getInstance(project: Project): OpenCodePlugin =
            project.getService(OpenCodePlugin::class.java)
    }
}

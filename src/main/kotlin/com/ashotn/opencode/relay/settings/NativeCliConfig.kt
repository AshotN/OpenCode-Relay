package com.ashotn.opencode.relay.settings

import com.ashotn.opencode.relay.OpenCodeInfoChangedListener
import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.util.showNotification
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Service(Service.Level.PROJECT)
internal class NativeCliConfig(private val project: Project, private val scope: CoroutineScope) {
    var contents: JsonObject? = null
        private set
    var changing = false
        private set
    private var config: NativeCliConfigFile? = null
    private var watchJob: Job? = null
    private var writeJob: Job? = null

    init {
        project.messageBus.connect(scope).subscribe(
            OpenCodeInfoChangedListener.TOPIC,
            OpenCodeInfoChangedListener { restartWatcher() },
        )
        project.messageBus.connect(scope).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { old, new ->
                if (old.serverEnvironmentVariables != new.serverEnvironmentVariables) restartWatcher()
            },
        )
        restartWatcher()
    }

    private fun restartWatcher() {
        watchJob?.cancel()
        writeJob?.cancel()
        config = null
        contents = null
        changing = false
        val executable = OpenCodePlugin.getInstance(project).openCodeInfo?.path ?: return
        val environment = OpenCodeSettings.getInstance(project).processEnvironmentVariables()
        watchJob = scope.launch(Dispatchers.EDT) {
            try {
                val native = runInterruptible(Dispatchers.IO) {
                    NativeCliConfigFile(
                        OpenCodeProcessEnvironment.tuiConfigDirectory(executable, environment).resolve("cli.json"),
                        OpenCodeProcessEnvironment.serviceRegistrationFile(environment).parent.resolve("locks"),
                    )
                }
                config = native
                native.changes().collect {
                    contents = runInterruptible(Dispatchers.IO) {
                        runCatching { native.read() }.getOrNull()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                config = null
                contents = null
                project.showNotification(
                    "Native CLI configuration unavailable",
                    "Unable to locate or watch the native CLI configuration.",
                    NotificationType.WARNING,
                )
            }
        }
    }

    fun update(path: List<String>, transform: (JsonElement?) -> JsonElement) {
        val native = config ?: return
        if (changing || contents == null) return
        changing = true
        writeJob = scope.launch(Dispatchers.EDT) {
            try {
                runInterruptible(Dispatchers.IO) {
                    native.update(path, transform)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                project.showNotification(
                    "Unable to update native CLI configuration",
                    "The native CLI configuration could not be saved.",
                    NotificationType.WARNING,
                )
            } finally {
                if (config === native) changing = false
            }
        }
    }
}

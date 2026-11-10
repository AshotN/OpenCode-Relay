package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.api.service.ManagedServiceClient
import com.ashotn.opencode.relay.api.service.serviceRegistrationChanges
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.shareIn

@Service(Service.Level.PROJECT)
internal class OpenCodeEventService(project: Project, scope: CoroutineScope) {
    private val relayEnvVars = MutableStateFlow(OpenCodeSettings.getInstance(project).serverEnvironmentVariables)
    private val client = OpenCodeEventClient(readConnection = { ManagedServiceClient().readConnection(project) })

    @OptIn(ExperimentalCoroutinesApi::class)
    val events: SharedFlow<OpenCodeEvent> = relayEnvVars
        .flatMapLatest { environment ->
            val registration = try {
                OpenCodeProcessEnvironment.serviceRegistrationFile(environment.associate { it.name to it.value })
            } catch (error: IllegalArgumentException) {
                project.showNotification(
                    "Invalid OpenCode environment",
                    "Cannot locate the native service: ${error.message}. " +
                        "Check Environment in OpenCode Relay settings.",
                    NotificationType.ERROR,
                )
                null
            }
            if (registration == null) client.events()
            else serviceRegistrationChanges(registration).flatMapLatest { client.events() }
        }
        .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

    init {
        project.messageBus.connect(scope).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { _, new -> relayEnvVars.value = new.serverEnvironmentVariables },
        )
    }
}

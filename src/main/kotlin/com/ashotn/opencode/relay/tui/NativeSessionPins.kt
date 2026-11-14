package com.ashotn.opencode.relay.tui

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.OpenCodeSettingsChangedListener
import com.ashotn.opencode.relay.util.nativeFileChanges
import com.google.gson.JsonParser
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
internal class NativeSessionPins(project: Project, scope: CoroutineScope) {
    private val environment = MutableStateFlow(OpenCodeSettings.getInstance(project).serverEnvironmentVariables)

    @OptIn(ExperimentalCoroutinesApi::class)
    val pins = environment.flatMapLatest { variables ->
        val file = try {
            OpenCodeProcessEnvironment.serviceRegistrationFile(variables.associate { it.name to it.value })
                .resolveSibling("session.json")
        } catch (_: IllegalArgumentException) {
            return@flatMapLatest flowOf(emptySet<String>())
        }
        nativeSessionPins(file)
    }.stateIn(scope, SharingStarted.WhileSubscribed(), emptySet())

    init {
        project.messageBus.connect(scope).subscribe(
            OpenCodeSettingsChangedListener.TOPIC,
            OpenCodeSettingsChangedListener { _, new -> environment.value = new.serverEnvironmentVariables },
        )
    }
}

internal fun nativeSessionPins(file: Path) = flow {
    var pins = emptySet<String>()
    nativeFileChanges(file, maxFailures = 3).collect {
        pins = try {
            // shortcut: OpenCode v2.3 stores pins outside the API; revisit if a public pin API replaces this file.
            val root = JsonParser.parseString(Files.readString(file)).asJsonObject
            val values = root.getAsJsonArray("pinned") ?: error("Missing pinned sessions")
            values.map { value ->
                require(value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotBlank())
                value.asString
            }.toSet()
        } catch (_: NoSuchFileException) {
            emptySet()
        } catch (_: Exception) {
            pins
        }
        emit(pins)
    }
}.distinctUntilChanged().catch { error ->
    if (error !is IOException) throw error
    logger<NativeSessionPins>().warn("Stopped watching session pins after 3 consecutive I/O failures.", error)
}.flowOn(Dispatchers.IO)

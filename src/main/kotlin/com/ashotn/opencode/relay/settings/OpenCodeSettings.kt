package com.ashotn.opencode.relay.settings

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.annotations.OptionTag

@Service(Service.Level.PROJECT)
@State(
    name = "OpenCodeRelaySettings",
    storages = [Storage(StoragePathMacros.WORKSPACE_FILE)]
)
class OpenCodeSettings : PersistentStateComponent<OpenCodeSettings.State> {

    companion object {
        fun getInstance(project: Project): OpenCodeSettings =
            project.getService(OpenCodeSettings::class.java)
    }

    data class EnvironmentVariable(
        var name: String = "",
        var value: String = "",
    )

    enum class TerminalEngine {
        /** JBTerminalWidget (classic terminal plugin, works on all supported IDE versions). */
        CLASSIC,

        /** TerminalToolWindowTabsManager (reworked terminal, requires IntelliJ 2026.2+). */
        REWORKED,
    }

    data class State(
        var serverEnvironmentVariables: MutableList<EnvironmentVariable> = mutableListOf(),
        // Ignore the V1 saved path so upgrades return to V2 executable discovery.
        @field:OptionTag("v2ExecutablePath")
        var executablePath: String = "",
        var inlineDiffEnabled: Boolean = true,
        var relayCompanionEnabled: Boolean = true,
        var relayPromptEnabled: Boolean = true,
        var autoConnectJetBrainsMcp: Boolean = true,
        var inlineTerminalEnabled: Boolean = true,
        var sessionsSectionVisible: Boolean = true,
        var terminalEngine: TerminalEngine = TerminalEngine.CLASSIC,
    )

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state.deepCopy()
    }

    var serverEnvironmentVariables: List<EnvironmentVariable>
        get() = state.serverEnvironmentVariables.map { it.copy() }
        set(value) {
            state.serverEnvironmentVariables = value.map { it.copy() }.toMutableList()
        }

    var executablePath: String
        get() = state.executablePath
        set(value) {
            state.executablePath = value
        }

    var inlineDiffEnabled: Boolean
        get() = state.inlineDiffEnabled
        set(value) {
            state.inlineDiffEnabled = value
        }

    var relayCompanionEnabled: Boolean
        get() = state.relayCompanionEnabled
        set(value) {
            state.relayCompanionEnabled = value
        }

    var relayPromptEnabled: Boolean
        get() = state.relayPromptEnabled
        set(value) {
            state.relayPromptEnabled = value
        }

    var autoConnectJetBrainsMcp: Boolean
        get() = state.autoConnectJetBrainsMcp
        set(value) {
            state.autoConnectJetBrainsMcp = value
        }

    var inlineTerminalEnabled: Boolean
        get() = state.inlineTerminalEnabled
        set(value) {
            state.inlineTerminalEnabled = value
        }

    var sessionsSectionVisible: Boolean
        get() = state.sessionsSectionVisible
        set(value) {
            state.sessionsSectionVisible = value
        }

    var terminalEngine: TerminalEngine
        get() = state.terminalEngine
        set(value) {
            state.terminalEngine = value
        }

}

fun OpenCodeSettings.State.deepCopy(): OpenCodeSettings.State = copy(
    serverEnvironmentVariables = serverEnvironmentVariables.map { it.copy() }.toMutableList(),
)

fun OpenCodeSettings.snapshot(): OpenCodeSettingsSnapshot = state.toSnapshot()

fun OpenCodeSettings.State.toSnapshot(): OpenCodeSettingsSnapshot = OpenCodeSettingsSnapshot(
    serverEnvironmentVariables = serverEnvironmentVariables.map { it.copy() },
    executablePath = executablePath,
    inlineDiffEnabled = inlineDiffEnabled,
    relayCompanionEnabled = relayCompanionEnabled,
    relayPromptEnabled = relayPromptEnabled,
    autoConnectJetBrainsMcp = autoConnectJetBrainsMcp,
    inlineTerminalEnabled = inlineTerminalEnabled,
    sessionsSectionVisible = sessionsSectionVisible,
    terminalEngine = terminalEngine,
)

fun OpenCodeSettings.processEnvironmentVariables(overrides: Map<String, String> = emptyMap()): Map<String, String> =
    serverEnvironmentVariables.associate { it.name to it.value } + overrides

internal const val REWORKED_TERMINAL_MIN_BASELINE_VERSION: Int = 262

internal fun isReworkedTerminalSupported(
    baselineVersion: Int = ApplicationInfo.getInstance().build.baselineVersion,
): Boolean = baselineVersion >= REWORKED_TERMINAL_MIN_BASELINE_VERSION

internal fun OpenCodeSettings.TerminalEngine.effectiveForIde(
    baselineVersion: Int = ApplicationInfo.getInstance().build.baselineVersion,
): OpenCodeSettings.TerminalEngine =
    if (this == OpenCodeSettings.TerminalEngine.REWORKED && !isReworkedTerminalSupported(baselineVersion)) {
        OpenCodeSettings.TerminalEngine.CLASSIC
    } else {
        this
    }

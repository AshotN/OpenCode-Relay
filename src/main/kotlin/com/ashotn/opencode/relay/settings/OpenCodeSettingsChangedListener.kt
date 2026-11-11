package com.ashotn.opencode.relay.settings

import com.intellij.util.messages.Topic

data class OpenCodeSettingsSnapshot(
    val serverEnvironmentVariables: List<OpenCodeSettings.EnvironmentVariable>,
    val executablePath: String,
    val inlineDiffEnabled: Boolean,
    val relayCompanionEnabled: Boolean,
    val relayPromptEnabled: Boolean,
    val autoConnectJetBrainsMcp: Boolean,
    val inlineTerminalEnabled: Boolean,
    val sessionsSectionVisible: Boolean,
    val terminalEngine: OpenCodeSettings.TerminalEngine,
)

fun interface OpenCodeSettingsChangedListener {
    companion object {
        @JvmField
        val TOPIC = Topic.create("OpenCode Settings Changed", OpenCodeSettingsChangedListener::class.java)
    }

    fun onSettingsChanged(oldSettings: OpenCodeSettingsSnapshot, newSettings: OpenCodeSettingsSnapshot)
}

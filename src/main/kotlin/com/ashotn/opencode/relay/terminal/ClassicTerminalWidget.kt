package com.ashotn.opencode.relay.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.JBTerminalPanel
import com.intellij.terminal.JBTerminalSystemSettingsProviderBase
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.settings.SettingsProvider
import org.jetbrains.plugins.terminal.JBTerminalSystemSettingsProvider
import org.jetbrains.plugins.terminal.ShellTerminalWidget
import java.awt.event.MouseEvent

internal class ClassicTerminalWidget(
    project: Project,
    settings: JBTerminalSystemSettingsProvider,
    parent: Disposable,
) : ShellTerminalWidget(project, settings, parent) {
    override fun createTerminalPanel(
        settingsProvider: SettingsProvider,
        styleState: StyleState,
        textBuffer: TerminalTextBuffer,
    ): JBTerminalPanel {
        val panel = object : JBTerminalPanel(settingsProvider as JBTerminalSystemSettingsProviderBase, textBuffer, styleState) {
            // Disable native selection while OpenCode handles mouse drags.
            override fun isLocalMouseAction(event: MouseEvent): Boolean =
                super.isLocalMouseAction(event) && !(settingsProvider.enableMouseReporting() && isRemoteMouseAction(event))
        }
        Disposer.register(this, panel)
        return panel
    }
}

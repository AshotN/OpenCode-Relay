package com.ashotn.opencode.relay.actions

import com.ashotn.opencode.relay.OpenCodePlugin
import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.processEnvironmentVariables
import com.ashotn.opencode.relay.util.applyStrings
import com.ashotn.opencode.relay.util.showNotification
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.TooltipDescriptionProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import java.io.File

class OpenTerminalAction(
    private val project: Project,
    private val startProcess: (ProcessBuilder) -> Unit = { it.start() },
) : AnAction(ActionStrings.OPEN_TERMINAL.text, ActionStrings.OPEN_TERMINAL.description, AllIcons.Debugger.Console),
    DumbAware, TooltipDescriptionProvider {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val hasExecutable = OpenCodePlugin.getInstance(project).openCodeInfo != null
        e.applyStrings(ActionStrings.OPEN_TERMINAL, !project.isDisposed && hasExecutable)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val executablePath = OpenCodePlugin.getInstance(project).openCodeInfo?.path ?: return
        val directory = project.basePath ?: return
        val environment = OpenCodeSettings.getInstance(project).processEnvironmentVariables()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!project.isDisposed) launchExternalTerminal(executablePath, directory, environment)
        }
    }

    private fun launchExternalTerminal(executablePath: String, directory: String, environment: Map<String, String>) {
        // Windows inherits the launch ENV; existing Unix terminal processes need it in the command too.
        val command = OpenCodeProcessEnvironment.tuiCommand(
            executablePath, directory, if (SystemInfo.isWindows) emptyMap() else environment,
        )
        val processCommand: List<String> = when {
            SystemInfo.isWindows -> listOf("cmd", "/c", "start", "\"\"") + command

            SystemInfo.isMac -> {
                val script = command.joinToString(" ", transform = ::shellQuote)
                listOf(
                    "osascript",
                    "-e",
                    "tell application \"Terminal\" to do script \"${escapeAppleScriptString(script)}\"",
                )
            }

            else -> findLinuxTerminalCommand(command, environment)
        }

        if (processCommand.isEmpty()) {
            project.showNotification(
                "Cannot open terminal",
                "No supported terminal emulator found.",
                NotificationType.ERROR,
            )
            return
        }

        try {
            val builder = ProcessBuilder(processCommand).directory(File(directory)).inheritIO()
            OpenCodeProcessEnvironment.configure(builder, environment)
            startProcess(builder)
        } catch (_: Exception) {
            project.showNotification(
                "Failed to open terminal",
                "Could not launch the OpenCode client in an external terminal.",
                NotificationType.ERROR,
            )
        }
    }

    private fun shellQuote(value: String): String =
        "'${value.replace("'", "'\"'\"'")}'"

    private fun escapeAppleScriptString(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun findLinuxTerminalCommand(command: List<String>, environment: Map<String, String>): List<String> {
        val path = OpenCodeProcessEnvironment.pathEnvironmentValue(environment) ?: return emptyList()
        val candidates = listOf(
            // Prefer the system-default terminal alternative where available.
            "x-terminal-emulator" to "-e",
            // Otherwise try common desktop terminals.
            "gnome-terminal" to "--",
            "ghostty" to "-e",
            "konsole" to "-e",
            "xfce4-terminal" to "-x",
            // Fall back to xterm when no desktop terminal is available.
            "xterm" to "-e",
        )

        for ((name, separator) in candidates) {
            val executable = path.split(File.pathSeparator).map { File(it, name) }
                .firstOrNull { it.isFile && it.canExecute() } ?: continue
            return listOf(executable.absolutePath, separator) + command
        }
        return emptyList()
    }
}

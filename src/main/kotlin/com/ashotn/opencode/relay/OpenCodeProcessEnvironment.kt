package com.ashotn.opencode.relay

import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import org.jetbrains.plugins.terminal.ShellStartupOptions
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object OpenCodeProcessEnvironment {

    fun tuiConfigDirectory(executablePath: String, environmentVariables: Map<String, String>): Path {
        val process = ProcessBuilder(executablePath, "debug", "paths", "config")
            .apply { configure(this, environmentVariables) }
            .start()
        try {
            val output = ProcessOutput()
            val handler = OSProcessHandler(process, "OpenCode debug paths config", Charsets.UTF_8)
            handler.addProcessListener(CapturingProcessAdapter(output))
            handler.startNotify()
            // Java's wait is interruptible; the IDE handler's timed wait consumes coroutine interrupts.
            check(process.waitFor(10, TimeUnit.SECONDS) && handler.waitFor(1000) && process.exitValue() == 0) {
                "Native config-directory query failed"
            }
            val directory = output.stdout.removeSuffix("\n").removeSuffix("\r")
            require(directory.isNotEmpty() && '\n' !in directory && '\r' !in directory) {
                "Native config-directory query returned an invalid path"
            }
            return Path.of(directory).also { require(it.isAbsolute) { "Native config directory must be absolute" } }
        } finally {
            process.destroyForcibly()
        }
    }

    fun serviceRegistrationFile(environmentVariables: Map<String, String>): Path {
        val environment = System.getenv().toMutableMap()
        applyEnvironmentVariables(environment, environmentVariables)
        val homeVariable = if (SystemInfo.isWindows) "USERPROFILE" else "HOME"
        val (source, stateHome) = when {
            !environment["XDG_STATE_HOME"].isNullOrEmpty() ->
                "XDG_STATE_HOME" to environment.getValue("XDG_STATE_HOME")
            !environment[homeVariable].isNullOrEmpty() ->
                homeVariable to "${environment.getValue(homeVariable)}/.local/state"
            else -> "user.home" to "${System.getProperty("user.home")}/.local/state"
        }
        val error = "$source must be a valid absolute path"
        return try {
            Path.of(stateHome, "opencode", "service.json").also { require(it.isAbsolute) { error } }
        } catch (_: InvalidPathException) {
            throw IllegalArgumentException(error)
        }
    }

    fun tuiStartupOptions(
        executablePath: String,
        workingDirectory: String,
        environmentVariables: Map<String, String>,
    ): ShellStartupOptions {
        val environment = linkedMapOf<String, String>()
        applyEnvironmentVariables(environment, environmentVariables)
        return ShellStartupOptions.Builder()
            .workingDirectory(workingDirectory)
            .shellCommand(listOf(executablePath, workingDirectory))
            .envVariables(environment)
            .build()
    }

    fun tuiCommand(
        executablePath: String,
        workingDirectory: String,
        environmentVariables: Map<String, String> = emptyMap(),
    ): List<String> {
        val command = listOf(executablePath, workingDirectory)
        val environment = linkedMapOf<String, String>()
        applyEnvironmentVariables(environment, environmentVariables)
        if (environment.isEmpty()) return command

        return if (SystemInfo.isWindows) {
            listOf("cmd", "/c", buildWindowsTerminalCommand(command, environment))
        } else {
            listOf("/usr/bin/env") + environment.map { (name, value) -> "$name=$value" } + command
        }
    }

    internal var userEnvironmentProvider: () -> Map<String, String> = { EnvironmentUtil.getEnvironmentMap() }

    fun configure(
        processBuilder: ProcessBuilder,
        environmentVariables: Map<String, String> = emptyMap(),
    ) {
        val environment = processBuilder.environment()
        pathEnvironmentValue()?.let { setPath(environment, it) }
        applyEnvironmentVariables(environment, environmentVariables)
    }

    fun pathEnvironmentValue(environmentVariables: Map<String, String> = emptyMap()): String? =
        environmentVariables.entries.firstOrNull { it.key.trim().equals("PATH", ignoreCase = true) }?.value
            ?: pathValue(userEnvironment()) ?: System.getenv("PATH")?.takeIf { it.isNotBlank() }

    private fun applyEnvironmentVariables(
        environment: MutableMap<String, String>,
        environmentVariables: Map<String, String>,
    ) {
        environmentVariables.forEach { (name, value) ->
            val normalizedName = name.trim()
            if (normalizedName.isBlank()) return@forEach

            val key = environment.keys.firstOrNull { it.equals(normalizedName, ignoreCase = true) } ?: normalizedName
            environment[key] = value
        }
    }

    private fun userEnvironment(): Map<String, String> =
        runCatching { userEnvironmentProvider() }.getOrDefault(emptyMap())

    private fun pathValue(environment: Map<String, String>): String? =
        environment.entries
            .firstOrNull { it.key.equals("PATH", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }

    private fun setPath(environment: MutableMap<String, String>, path: String) {
        val pathKey = environment.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
        environment[pathKey] = path
    }

    private fun buildWindowsTerminalCommand(
        command: List<String>,
        environment: Map<String, String>,
    ): String = buildString {
        environment.forEach { (name, value) ->
            append("set \"")
            append(name)
            append('=')
            append(value.replace("\"", "\"\""))
            append("\" && ")
        }
        append(command.joinToString(" ") { windowsQuote(it) })
    }

    private fun windowsQuote(value: String): String =
        "\"${value.replace("\"", "\\\"")}\""

}

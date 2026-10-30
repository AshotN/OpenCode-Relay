package com.ashotn.opencode.relay

import com.intellij.execution.process.CapturingProcessAdapter
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessOutput
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object OpenCodeProcessEnvironment {

    //TODO: Remove later
    const val DEVELOPMENT_LAUNCHER_PROPERTY = "opencode.relay.devLauncher"
    const val DEVELOPMENT_SERVICE_REGISTRATION_PROPERTY = "opencode.relay.devServiceRegistration"

    fun developmentLauncherPath(): String? = System.getProperty(DEVELOPMENT_LAUNCHER_PROPERTY)

    fun tuiConfigDirectory(executablePath: String, environmentVariables: Map<String, String>): Path {
        val process = ProcessBuilder(command(executablePath, "debug", "paths", "config"))
            .apply { configure(this, executablePath, environmentVariables) }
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
        // TODO: Remove this temporary sandbox override when retiring the forced private V2 launcher.
        if (developmentLauncherPath() != null) {
            val path = System.getProperty(DEVELOPMENT_SERVICE_REGISTRATION_PROPERTY)
            require(!path.isNullOrBlank()) { "Private V2 service registration must be configured" }
            val home = environment["HOME"]
            require(!home.isNullOrBlank() && Path.of(home).isAbsolute) { "Private V2 launcher HOME must be absolute" }
            return Path.of(home).resolve(path)
        }

        val home = environment[if (SystemInfo.isWindows) "USERPROFILE" else "HOME"]
            ?.takeIf { it.isNotEmpty() } ?: System.getProperty("user.home")
        val stateHome = environment["XDG_STATE_HOME"]?.takeIf { it.isNotEmpty() }
            ?: "$home/.local/state"
        return Path.of(stateHome, "opencode", "service.json").also {
            require(it.isAbsolute) { "Native service state root must be absolute" }
        }
    }

    fun command(executablePath: String, vararg arguments: String): List<String> =
        if (developmentLauncherPath() != null) {
            require(executablePath == developmentLauncherPath()) { "Development launches must use the private V2 launcher" }
            listOf("bash", executablePath) + arguments
        } else {
            listOf(executablePath) + arguments
        }

    fun tuiCommand(
        executablePath: String,
        workingDirectory: String,
        environmentVariables: Map<String, String> = emptyMap(),
    ): List<String> = terminalCommand(
        if (developmentLauncherPath() != null) command(executablePath, "--tui")
        else command(executablePath, workingDirectory),
        environmentVariables,
    )

    internal var userEnvironmentProvider: () -> Map<String, String> = { EnvironmentUtil.getEnvironmentMap() }

    fun configure(
        processBuilder: ProcessBuilder,
        executablePath: String,
        environmentVariables: Map<String, String> = emptyMap(),
    ) {
        val environment = processBuilder.environment()
        pathEnvironmentValue()?.let { setPath(environment, it) }
        applyEnvironmentVariables(environment, environmentVariables)
        nvmBinDirectory(executablePath)?.let { binDir ->
            prependPath(environment, binDir)
        }
    }

    fun pathEnvironmentValue(environmentVariables: Map<String, String> = emptyMap()): String? =
        environmentVariables.entries.firstOrNull { it.key.trim().equals("PATH", ignoreCase = true) }?.value
            ?: pathValue(userEnvironment()) ?: System.getenv("PATH")?.takeIf { it.isNotBlank() }

    fun terminalCommand(
        command: List<String>,
        environmentVariables: Map<String, String>,
    ): List<String> {
        if (command.isEmpty()) return command

        val environment = linkedMapOf<String, String>()
        applyEnvironmentVariables(environment, environmentVariables)
        nvmBinDirectory(command.first())?.let { binDir ->
            prependPath(environment, binDir)
        }
        if (environment.isEmpty()) return command

        return if (SystemInfo.isWindows) {
            listOf("cmd", "/c", buildWindowsTerminalCommand(command, environment))
        } else {
            listOf("/usr/bin/env") + environment.map { (name, value) -> "$name=$value" } + command
        }
    }

    private fun nvmBinDirectory(executablePath: String): String? {
        val executable = File(executablePath)
        val parent = executable.parentFile ?: return null
        val normalizedParent = parent.invariantSeparatorsPath
        val normalizedExecutable = executable.invariantSeparatorsPath

        return if (
            normalizedParent.endsWith("/bin") &&
            normalizedExecutable.contains("/.nvm/versions/node/")
        ) {
            parent.absolutePath
        } else {
            null
        }
    }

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

    private fun prependPath(environment: MutableMap<String, String>, directory: String) {
        val pathKey = environment.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
        environment[pathKey] = pathWithPrependedDirectory(environment[pathKey], directory)
    }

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

    private fun pathWithPrependedDirectory(currentPath: String?, directory: String): String {
        val pathEntries = currentPath.orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
        if (pathEntries.any { it == directory }) return currentPath.orEmpty()

        return if (currentPath.isNullOrBlank()) {
            directory
        } else {
            directory + File.pathSeparator + currentPath
        }
    }
}

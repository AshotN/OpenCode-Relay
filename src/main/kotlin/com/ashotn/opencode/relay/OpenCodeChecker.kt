package com.ashotn.opencode.relay

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class OpenCodeInfo(val path: String, val version: String)

object OpenCodeChecker {

    private val log = logger<OpenCodeChecker>()
    private const val COMMAND_TIMEOUT_SECONDS = 10L
    private const val OUTPUT_JOIN_TIMEOUT_MILLIS = 1_000L

    private data class CommandResult(
        val exitCode: Int?,
        val output: String,
        val timedOut: Boolean,
    )

    private val osSpecificInstallLocations: List<String>
        get() = when {
            SystemInfo.isWindows -> {
                val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
                buildList {
                    appData?.let {
                        add("$it\\npm\\opencode")
                        add("$it\\npm\\opencode.cmd")
                        addAll(desktopInstallLocations(it, "opencode-cli.exe"))
                    }
                }
            }

            SystemInfo.isMac -> {
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                buildList {
                    add("/usr/local/bin/opencode")    // Homebrew (Intel Mac)
                    add("/opt/homebrew/bin/opencode") // Homebrew (Apple Silicon)
                    home?.let {
                        add("$it/.opencode/bin/opencode")
                        add("$it/.local/bin/opencode")
                        add("$it/.bun/bin/opencode")
                        add("$it/.npm-global/bin/opencode")
                        addAll(desktopInstallLocations("$it/Library/Application Support", "opencode-cli"))
                    }
                }
            }

            SystemInfo.isLinux -> {
                val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                val appData = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: home?.let { "$it/.config" }
                buildList {
                    add("/usr/bin/opencode")
                    home?.let {
                        add("$it/.opencode/bin/opencode")
                        add("$it/.local/bin/opencode")
                        add("$it/.bun/bin/opencode")
                        add("$it/.npm-global/bin/opencode")
                    }
                    appData?.let { addAll(desktopInstallLocations(it, "opencode-cli")) }
                }
            }

            else -> emptyList()
        }

    // shortcut: Desktop candidates are unsorted; order them only if retained versions cause issues.
    internal fun desktopInstallLocations(appData: String, executableName: String): List<String> =
        File(appData, "ai.opencode.desktop/cli").listFiles { file -> file.isDirectory }
            ?.map { File(it, executableName).path }.orEmpty()

    /**
     * Returns an [OpenCodeInfo] containing the resolved path and version of the `opencode`
     * executable, or null if no valid executable is found.
     *
     * If [userProvidedPath] is non-blank, it is validated (file exists, is runnable on this OS, and
     * reports an OpenCode V2 version via `--version`). If it does not pass validation, a warning is
     * logged and null is returned immediately (auto-resolve is NOT attempted).
     *
     * If [userProvidedPath] is blank or null, the auto-resolve strategy is used:
     * PATH entries are searched first, followed by common install locations. The first
     * candidate that passes all validation gates is returned.
     */
    fun findExecutable(
        userProvidedPath: String? = null,
        environmentVariables: Map<String, String> = emptyMap(),
    ): OpenCodeInfo? {
        val normalizedUserProvidedPath = normalizeUserProvidedPath(userProvidedPath) ?: return autoResolve(environmentVariables)

        val file = File(normalizedUserProvidedPath)
        if (!isCandidateFile(file)) {
            log.warn(
                "OpenCode executable at user-provided path is invalid: $normalizedUserProvidedPath " +
                        "(exists=${file.exists()}, isFile=${file.isFile}, canExecute=${file.canExecute()}, os=${SystemInfo.OS_NAME})"
            )
            return null
        }

        val absolutePath = file.absolutePath
        return validateCandidate(absolutePath, environmentVariables) ?: run {
            log.warn("OpenCode executable at user-provided path failed validation: $absolutePath")
            null
        }
    }

    private fun autoResolve(environmentVariables: Map<String, String>): OpenCodeInfo? {
        val executableNames =
            if (SystemInfo.isWindows) {
                listOf("opencode", "opencode.exe", "opencode.cmd", "opencode-cli.exe")
            } else {
                listOf("opencode")
            }

        val pathEnv = OpenCodeProcessEnvironment.pathEnvironmentValue(environmentVariables)
        if (pathEnv.isNullOrBlank()) {
            log.debug("PATH environment variable is empty; skipping PATH scan")
        } else {
            for (dir in pathEnv.split(File.pathSeparator)) {
                if (dir.isBlank()) continue
                for (executableName in executableNames) {
                    val candidate = File(dir, executableName)
                    if (isCandidateFile(candidate)) {
                        validateCandidate(candidate.absolutePath, environmentVariables)?.let { return it }
                    }
                }
            }
        }

        for (path in osSpecificInstallLocations) {
            val candidate = File(path)
            if (isCandidateFile(candidate)) {
                validateCandidate(candidate.absolutePath, environmentVariables)?.let { return it }
            }
        }

        return null
    }

    private fun normalizeUserProvidedPath(path: String?): String? {
        return path
            ?.trim()
            ?.removeSurrounding("\"")
            ?.removeSurrounding("'")
            ?.takeIf { it.isNotBlank() }
    }

    private fun isCandidateFile(candidate: File): Boolean =
        candidate.isFile && (SystemInfo.isWindows || candidate.canExecute())

    private fun validateCandidate(path: String, environmentVariables: Map<String, String>): OpenCodeInfo? {
        val version = getVersion(path, environmentVariables) ?: return null
        return OpenCodeInfo(path, version)
    }

    private fun getVersion(path: String, environmentVariables: Map<String, String>): String? {
        val result = runCommand(path, environmentVariables) ?: return null

        if (result.timedOut) {
            log.warn("OpenCode --version timed out for: $path")
            return null
        }

        val exitCode = result.exitCode
        if (exitCode != 0) {
            log.warn("OpenCode --version exited with code $exitCode for: $path")
            return null
        }

        val output = result.output
        if (output.isBlank()) {
            log.warn("OpenCode --version returned empty output for: $path")
            return null
        }

        val version = parseVersion(output)
        if (version == null) {
            log.warn("Expected OpenCode V2 version output for: $path. Output: '$output'")
            return null
        }

        return version
    }

    internal fun parseVersion(output: String): String? =
        Regex("^opencode v(2\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?)$")
            .matchEntire(output.trim())?.groupValues?.get(1)

    private fun runCommand(path: String, environmentVariables: Map<String, String>): CommandResult? {
        return try {
            val process = ProcessBuilder(path, "--version")
                .redirectErrorStream(true)
                .apply { OpenCodeProcessEnvironment.configure(this, environmentVariables) }
                .start()

            var output = ""
            val readerThread = thread(start = true, isDaemon = true, name = "opencode-checker-version") {
                output = process.inputStream.bufferedReader().use { it.readText() }
            }

            val completed = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
                runCatching { process.inputStream.close() }
                readerThread.join(OUTPUT_JOIN_TIMEOUT_MILLIS)
                return CommandResult(exitCode = null, output = output.trim(), timedOut = true)
            }

            readerThread.join(OUTPUT_JOIN_TIMEOUT_MILLIS)
            if (readerThread.isAlive) {
                log.warn("OpenCode command output reader did not finish for: $path --version")
            }

            CommandResult(exitCode = process.exitValue(), output = output.trim(), timedOut = false)
        } catch (e: Exception) {
            log.warn("Failed to run command '--version' for: $path", e)
            null
        }
    }

}

package com.ashotn.opencode.relay

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OpenCodeCheckerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `Desktop discovery scans version directories and tolerates missing installations`() {
        val appData = temporary.root.path
        val executable = "opencode-cli.exe"
        assertEquals(emptyList(), OpenCodeChecker.desktopInstallLocations(appData, executable))

        val folder = temporary.newFolder("ai.opencode.desktop", "cli", "2.3.0-x64")
        val launcher = folder.resolve(executable).apply { createNewFile() }
        assertEquals(listOf(launcher.path), OpenCodeChecker.desktopInstallLocations(appData, executable))
    }

    @Test
    fun `only blank executable settings use PATH discovery and the client inherits the probe environment`() {
        val directory = temporary.newFolder(".nvm", "versions", "node", "v20", "bin")
        val launcher = directory.resolve("opencode").apply {
            writeText("""
                #!/bin/sh
                printf '%s:%s:%s\n' "${'$'}1" "${'$'}PATH" "${'$'}XDG_DATA_HOME" >> "${'$'}RELAY_PROBE_LOG"
                if [ "${'$'}1" = --version ]; then echo 'opencode v2.1.4'; fi
            """.trimIndent())
            setExecutable(true)
        }
        val probeLog = temporary.newFile()
        val path = "${temporary.root.path}:${directory.path}"
        val dataRoot = temporary.root.resolve("work data").path
        val environment = mapOf("PATH" to path, "XDG_DATA_HOME" to dataRoot, "RELAY_PROBE_LOG" to probeLog.path)

        assertNull(OpenCodeChecker.findExecutable(directory.resolve("missing").path, environment))
        assertEquals(OpenCodeInfo(launcher.path, "2.1.4"), OpenCodeChecker.findExecutable(null, environment))
        val command = OpenCodeProcessEnvironment.tuiCommand(launcher.path, "/project", environment)
        assertEquals(0, ProcessBuilder(command).start().waitFor())
        assertEquals(listOf("--version:$path:$dataRoot", "/project:$path:$dataRoot"), probeLog.readLines())
    }

    @Test
    fun `version parser rejects V1 and unrelated output`() {
        assertNull(OpenCodeChecker.parseVersion("1.16.0"))
        assertNull(OpenCodeChecker.parseVersion("opencode v1.16.0"))
        assertNull(OpenCodeChecker.parseVersion("other-tool v2.1.4"))
    }
}

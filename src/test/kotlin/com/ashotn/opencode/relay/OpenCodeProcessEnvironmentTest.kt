package com.ashotn.opencode.relay

import com.intellij.openapi.util.SystemInfo
import org.junit.After
import org.junit.Test
import java.nio.file.Path
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class OpenCodeProcessEnvironmentTest {

    private val defaultUserEnvironmentProvider = OpenCodeProcessEnvironment.userEnvironmentProvider

    @After
    fun resetUserEnvironmentProvider() {
        OpenCodeProcessEnvironment.userEnvironmentProvider = defaultUserEnvironmentProvider
    }

    @Test
    fun `config query uses native stdout and environment and rejects failed or malformed output`() {
        val root = Files.createTempDirectory("relay config query ").toFile()
        try {
            val executable = root.resolve("opencode").apply {
                writeText("""
                    #!/bin/sh
                    [ "${'$'}#" = 3 ] && [ "${'$'}1" = debug ] && [ "${'$'}2" = paths ] && [ "${'$'}3" = config ] || exit 2
                    printf 'native diagnostic\n' >&2
                    printf '%s\r\n' "${'$'}RELAY_QUERY_RESULT"
                    exit "${'$'}{RELAY_QUERY_EXIT:-0}"
                """.trimIndent())
                setExecutable(true)
            }
            val expected = root.resolve("native config with trailing space ").toPath()
            val environment = mapOf("RELAY_QUERY_RESULT" to expected.toString(), "OPENCODE_CONFIG_DIR" to "/not-the-result")
            assertEquals(expected, OpenCodeProcessEnvironment.tuiConfigDirectory(executable.path, environment))
            assertFailsWith<IllegalStateException> {
                OpenCodeProcessEnvironment.tuiConfigDirectory(executable.path, environment + ("RELAY_QUERY_EXIT" to "1"))
            }
            for (invalid in listOf("", "relative/path", "/path\nextra output")) {
                assertFailsWith<IllegalArgumentException> {
                    OpenCodeProcessEnvironment.tuiConfigDirectory(executable.path, environment + ("RELAY_QUERY_RESULT" to invalid))
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `discovery follows configured state root rather than config or data roots`() {
        val root = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()
        assertEquals(
            root.resolve("work state/opencode/service.json"),
            OpenCodeProcessEnvironment.serviceRegistrationFile(mapOf(
                " XDG_STATE_HOME " to root.resolve("work state").toString(),
                "XDG_DATA_HOME" to root.resolve("other data").toString(),
                "OPENCODE_CONFIG_DIR" to root.resolve("other config").toString(),
            )),
        )
        assertEquals(
            root.resolve(".local/state/opencode/service.json"),
            OpenCodeProcessEnvironment.serviceRegistrationFile(mapOf(
                "XDG_STATE_HOME" to "", "HOME" to root.toString(), "USERPROFILE" to root.toString(),
            )),
        )
    }

    @Test
    fun `discovery errors identify invalid input without exposing its value`() {
        for ((environment, source) in listOf(
            mapOf("XDG_STATE_HOME" to "relative/state") to "XDG_STATE_HOME",
            mapOf("XDG_STATE_HOME" to "invalid\u0000value") to "XDG_STATE_HOME",
            mapOf("XDG_STATE_HOME" to "", "HOME" to "relative/home", "USERPROFILE" to "relative/home") to
                if (SystemInfo.isWindows) "USERPROFILE" else "HOME",
        )) {
            val error = assertFailsWith<IllegalArgumentException> {
                OpenCodeProcessEnvironment.serviceRegistrationFile(environment)
            }
            assertEquals("$source must be a valid absolute path", error.message)
        }
    }

    @Test
    fun `configure inherits only PATH from the shell`() {
        OpenCodeProcessEnvironment.userEnvironmentProvider = {
            mapOf("Path" to "/shell/bin", "SHELL_VAR" to "from-shell")
        }
        val processBuilder = ProcessBuilder("opencode")
        processBuilder.environment()["PATH"] = "/ide/bin"

        OpenCodeProcessEnvironment.configure(processBuilder)
        assertEquals("/shell/bin", processBuilder.environment()["PATH"])
        assertFalse(processBuilder.environment().containsKey("SHELL_VAR"))
    }

    @Test
    fun `embedded terminal passes arguments and environment without shell quoting or expansion`() {
        val executable = "C:\\Program Files\\OpenCode\\opencode-cli.exe"
        val directory = "C:\\project with spaces & symbols\\"
        val context = """{"directory":"C:\\project","guidance":"quoted \"text\"\nnext line"}"""
        val environment = mapOf(
            "RELAY_IDE_CONTEXT" to context,
            "RELAY_PROBE_VALUE" to "quotes \"quoted\" %PATH% ! caret ^ & |\nnext line",
            "PATH" to "C:\\custom bin",
        )

        val options = OpenCodeProcessEnvironment.tuiStartupOptions(executable, directory, environment)

        assertEquals(listOf(executable, directory), options.shellCommand)
        assertEquals(directory, options.workingDirectory)
        assertEquals(environment, options.envVariables)
    }
}

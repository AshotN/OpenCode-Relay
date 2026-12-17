package com.ashotn.opencode.relay.tui

import org.junit.Test
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TuiSessionPluginTest {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `shared installation updates owned code without editing configuration or projects`() {
        val root = Files.createTempDirectory("relay-tui-plugin")
        try {
            val globalConfig = root.resolve("native-config")
            val config = globalConfig.resolve("cli.json")
            Files.createDirectories(config.parent)
            val existing = """{"plugins":["keep-me"]}"""
            Files.writeString(config, existing)
            val other = globalConfig.resolve("plugins/other/tui.js")
            Files.createDirectories(other.parent)
            Files.writeString(other, "user plugin")
            TuiSessionPlugin.install(globalConfig)
            val script = globalConfig.resolve("plugins/opencode-relay-session-sync/tui.js")
            assertTrue(Files.readString(script).contains("ctx.ui.router.navigate"))
            assertTrue(Files.readString(script.resolveSibling("server.js")).contains("ctx.session.hook"))
            assertEquals(
                setOf("package.json", "tui.js", "server.js", "guidance-rpc.js"),
                Files.list(script.parent).use { paths -> paths.map { it.fileName.toString() }.toList().toSet() },
            )
            val modified = Files.getLastModifiedTime(script)
            TuiSessionPlugin.install(globalConfig)
            assertEquals(modified, Files.getLastModifiedTime(script))
            Files.writeString(script, "old Relay code")
            TuiSessionPlugin.install(globalConfig)
            assertTrue(Files.readString(script).contains("ctx.ui.router.navigate"))

            assertEquals(existing, Files.readString(config))
            assertEquals("user plugin", Files.readString(other))
            assertFalse(Files.exists(globalConfig.resolve("opencode.json")))
            assertFalse(Files.exists(root.resolve(".opencode")))
        } finally {
            root.deleteRecursively()
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `failed TUI installation never publishes a new server entry point`() {
        val root = Files.createTempDirectory("relay-tui-plugin-failure")
        try {
            val directory = root.resolve("plugins/opencode-relay-session-sync")
            Files.createDirectories(directory.resolve("tui.js"))
            Files.writeString(directory.resolve("tui.js/keep.txt"), "blocks replacement")
            kotlin.test.assertFailsWith<java.io.IOException> { TuiSessionPlugin.install(root) }
            assertFalse(Files.exists(directory.resolve("server.js")))
            assertFalse(Files.list(directory).use { it.anyMatch { path -> path.fileName.toString().endsWith(".tmp") } })
        } finally {
            root.deleteRecursively()
        }
    }
}

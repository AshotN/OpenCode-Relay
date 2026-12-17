package com.ashotn.opencode.relay.tui

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object TuiSessionPlugin {
    private const val PACKAGE_DIRECTORY = "plugins/opencode-relay-session-sync"
    private val files = listOf("package.json", "guidance-rpc.js", "tui.js", "server.js")

    /** Native discovery shares this owned package across IDEs without editing user configuration. */
    fun install(configDirectory: Path) {
        val directory = configDirectory.resolve(PACKAGE_DIRECTORY)
        Files.createDirectories(directory)
        // Publish the server entry point last, once its imports and TUI registration code are ready.
        for (name in files) {
            val content = TuiSessionPlugin::class.java.getResourceAsStream("/opencode-relay/session-sync/$name")
                ?.use { it.readBytes() } ?: error("Missing bundled Relay companion: $name")
            val destination = directory.resolve(name)
            if (Files.exists(destination) && Files.readAllBytes(destination).contentEquals(content)) continue
            val temporary = Files.createTempFile(directory, ".$name-", ".tmp")
            try {
                Files.write(temporary, content)
                try {
                    Files.move(
                        temporary,
                        destination,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
}

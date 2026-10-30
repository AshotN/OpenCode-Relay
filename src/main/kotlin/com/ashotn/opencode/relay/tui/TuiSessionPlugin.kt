package com.ashotn.opencode.relay.tui

import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object TuiSessionPlugin {
    /** Install only our package; preserve native configuration and other discovered plugins. */
    fun install(configDirectory: Path) {
        val directory = configDirectory.resolve("plugins/opencode-relay-session-sync")
        Files.createDirectories(directory)
        for (name in listOf("package.json", "tui.js")) {
            val content = TuiSessionPlugin::class.java.getResourceAsStream("/opencode-relay/session-sync/$name")
                ?.use { it.readBytes() } ?: error("Missing bundled TUI companion: $name")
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

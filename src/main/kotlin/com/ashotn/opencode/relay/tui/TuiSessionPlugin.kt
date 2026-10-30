package com.ashotn.opencode.relay.tui

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal object TuiSessionPlugin {
    private const val PACKAGE_DIRECTORY = "plugins/opencode-relay-session-sync"
    private val files = listOf("package.json", "guidance-rpc.js", "tui.js", "server.js")

    /** Install only our package; preserve native configuration and other discovered plugins. */
    fun install(projectDirectory: Path) {
        val directory = projectDirectory.resolve(".opencode/$PACKAGE_DIRECTORY")
        Files.createDirectories(directory)
        // Publish the server gate last, once both its imports and TUI registration code are ready.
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

    /** Remove only our code, including the former global installation; never delete user files. */
    fun uninstall(configDirectory: Path) {
        val directory = configDirectory.resolve(PACKAGE_DIRECTORY)
        for (name in files.asReversed()) Files.deleteIfExists(directory.resolve(name))
        try {
            Files.deleteIfExists(directory)
        } catch (_: DirectoryNotEmptyException) {
            // Preserve unrelated files in the package directory too.
        }
    }
}

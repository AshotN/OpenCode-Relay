package com.ashotn.opencode.relay.api.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.*
import kotlin.time.Duration.Companion.seconds

internal fun serviceRegistrationChanges(file: Path) = flow {
    while (currentCoroutineContext().isActive) {
        try {
            file.fileSystem.newWatchService().use { watcher ->
                var directory = file.parent
                while (!Files.isDirectory(directory) && directory.parent != null) directory = directory.parent
                directory.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                val entry = directory.relativize(file).getName(0)
                // Watch before discovery so a replacement cannot fall between the read and subscription.
                emit(Unit)

                while (currentCoroutineContext().isActive) {
                    val key = runInterruptible { watcher.take() }
                    val changed = key.pollEvents().any { it.kind() == OVERFLOW || it.context() == entry }
                    val valid = key.reset()
                    if (changed) emit(Unit)
                    if (!valid || changed && directory != file.parent) break
                }
            }
        } catch (_: IOException) {
            // Discovery can still retry while the registration directory is unavailable.
            emit(Unit)
        }
        delay(1.seconds)
    }
}.flowOn(Dispatchers.IO)

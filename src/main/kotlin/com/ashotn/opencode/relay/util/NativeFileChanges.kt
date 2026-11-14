package com.ashotn.opencode.relay.util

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

internal fun nativeFileChanges(file: Path, maxFailures: Int = Int.MAX_VALUE) = flow {
    var failures = 0
    while (currentCoroutineContext().isActive) {
        try {
            file.fileSystem.newWatchService().use { watcher ->
                var directory = file.parent
                while (!Files.isDirectory(directory) && directory.parent != null) directory = directory.parent
                directory.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                val entry = directory.relativize(file).getName(0)
                // Watch before reading so a replacement cannot fall between the read and subscription.
                emit(Unit)

                while (currentCoroutineContext().isActive) {
                    val key = runInterruptible { watcher.take() }
                    val changed = key.pollEvents().any { it.kind() == OVERFLOW || it.context() == entry }
                    val valid = key.reset()
                    failures = 0
                    if (changed) emit(Unit)
                    if (!valid || changed && directory != file.parent) break
                }
            }
        } catch (error: IOException) {
            if (++failures >= maxFailures) throw error
            // Retry while the directory is unavailable.
            emit(Unit)
        }
        delay(1.seconds)
    }
}.flowOn(Dispatchers.IO)

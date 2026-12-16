package com.ashotn.opencode.relay.api.service

import com.ashotn.opencode.relay.util.nativeFileChanges
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceRegistrationChangesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `discovers the first service when its state directory does not exist yet`() = runBlocking {
        val file = temporaryFolder.root.toPath().resolve("state/opencode/service.json")
        val snapshots = nativeFileChanges(file)
            .map { Files.exists(file) }
            .distinctUntilChanged()
            .produceIn(this)
        try {
            assertFalse(withTimeout(5_000) { snapshots.receive() })
            assertFalse(Files.exists(file.parent))
            Files.createDirectories(file.parent)
            Files.createFile(file)
            assertTrue(withTimeout(5_000) { snapshots.receive() })
        } finally {
            snapshots.cancel()
        }
    }
}

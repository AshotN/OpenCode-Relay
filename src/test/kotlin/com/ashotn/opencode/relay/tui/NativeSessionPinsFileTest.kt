package com.ashotn.opencode.relay.tui

import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class NativeSessionPinsFileTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `mirrors replacements but keeps the last valid pins until deletion`() = runBlocking {
        val file = temporary.root.toPath().resolve("session.json")
        val updates = nativeSessionPins(file).produceIn(this)
        suspend fun next() = withTimeout(5000) { updates.receive() }
        fun replace(text: String) {
            val replacement = file.resolveSibling("session.json.tmp")
            Files.writeString(replacement, text)
            Files.move(replacement, file, ATOMIC_MOVE, REPLACE_EXISTING)
        }
        try {
            assertEquals(emptySet(), next())
            assertFalse(Files.exists(file))
            val original = """{"pinned":["ses_first","ses_first","ses_second"],"other":"keep"}"""
            replace(original)
            assertEquals(setOf("ses_first", "ses_second"), next())
            assertEquals(original, Files.readString(file))
            for (invalid in listOf("{broken}", """{"pinned":[true]}""")) {
                replace(invalid)
                assertNull(withTimeoutOrNull(200) { updates.receive() })
                assertEquals(invalid, Files.readString(file))
            }
            replace("""{"pinned":["ses_second"]}""")
            assertEquals(setOf("ses_second"), next())
            Files.delete(file)
            assertEquals(emptySet(), next())
        } finally {
            updates.cancel()
        }
    }
}

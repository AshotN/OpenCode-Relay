package com.ashotn.opencode.relay.settings

import com.google.gson.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeCliConfigTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val file get() = temporary.root.toPath().resolve("cli.json")
    private val locks get() = temporary.root.toPath().resolve("locks")
    private val config get() = NativeCliConfigFile(file, locks)

    @Test
    fun `changes only the requested value and preserves comments trailing commas and unrelated data`() {
        val original = """
            {
              // Keep native settings, including Unicode 🚀 and exact number text.
              "counter": 123456789012345678901234567890,
              "session": {
                "permissions": "prompt", /* keep this comment */
                "thinking": "show",
              },
              "plugins": ["user-plugin", {"package": "other", "options": {"permissions": "prompt"}}],
            }
        """.trimIndent()
        Files.writeString(file, original)
        val path = listOf("session", "permissions")
        config.update(path) { JsonPrimitive("autoaccept") }
        val updated = original.replaceFirst("\"permissions\": \"prompt\"", "\"permissions\": \"autoaccept\"")
        assertEquals(updated, Files.readString(file))
    }

    @Test
    fun `adds missing settings without removing existing native content`() {
        val path = listOf("session", "permissions")
        Files.writeString(file, """{"session": {/* keep */ "thinking": "show",}}""")
        config.update(path) { JsonPrimitive("autoaccept") }
        assertEquals("autoaccept", config.read(path)?.asString)
        assertTrue("""/* keep */ "thinking": "show",""" in Files.readString(file))
    }

    @Test
    fun `missing or invalid config and a native owned lock leave the file untouched`() {
        assertFailsWith<NoSuchFileException> {
            config.update(listOf("session", "permissions")) { JsonPrimitive("autoaccept") }
        }
        assertFalse(Files.exists(file))

        for (invalid in listOf(
            "", "[]", "{broken}", "{} {}", "{\"session\": null}",
            "{\"session\": []}",
            "{\"session\": {}, \"session\": {}}",
        )) {
            Files.writeString(file, invalid)
            assertFails { config.update(listOf("session", "permissions")) { JsonPrimitive("autoaccept") } }
            assertEquals(invalid, Files.readString(file))
        }
        Files.writeString(file, "{}")
        val hash = MessageDigest.getInstance("SHA-1").digest(file.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val nativeLock = Files.createDirectory(locks.resolve("$hash.lock"))
        val metadata = Files.writeString(nativeLock.resolve("meta.json"), "native-owned")
        assertFailsWith<FileAlreadyExistsException> {
            config.update(listOf("session", "permissions")) { JsonPrimitive("autoaccept") }
        }
        assertEquals("{}", Files.readString(file))
        assertEquals("native-owned", Files.readString(metadata))
    }
}

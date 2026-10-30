package com.ashotn.opencode.relay.settings

import com.fasterxml.jackson.core.JsonFactoryBuilder
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.json.JsonReadFeature
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardWatchEventKinds.*
import java.security.MessageDigest

/** Native CLI settings, shared by all clients using this config root. */
internal class NativeCliConfigFile(val file: Path, private val locks: Path) {
    fun read(): JsonObject = parse(Files.readString(file)).element.asJsonObject

    fun read(path: List<String>): JsonElement? {
        require(path.isNotEmpty())

        return find(parse(Files.readString(file)), path)?.element
    }

    fun changes() = flow {
        file.fileSystem.newWatchService().use { watcher ->
            file.parent.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
            emit(Unit)

            while (currentCoroutineContext().isActive) {
                val key = runInterruptible { watcher.take() }
                val changed = key.pollEvents().any { it.kind() == OVERFLOW || it.context() == file.fileName }
                check(key.reset()) { "Native config directory is no longer watched" }

                if (changed) emit(Unit)
            }
        }
    }.flowOn(Dispatchers.IO)

    /** Transform one property under the native lock, creating missing parent objects. */
    fun update(path: List<String>, transform: (JsonElement?) -> JsonElement) {
        require(path.isNotEmpty())

        // Native Flock claims this same directory; a busy lock fails without overwriting another writer.
        val hash = MessageDigest.getInstance("SHA-1").digest(file.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        Files.createDirectories(locks)

        // shortcut: short edits need no heartbeat; add renewal if writes can exceed native's 60-second lock lease.
        val lock = Files.createDirectory(locks.resolve("$hash.lock"))
        try {
            val text = Files.readString(file)
            val root = parse(text)
            val previous = find(root, path)?.element

            // Gson's numeric equality rounds large decimals; compare their serialized values instead.
            val previousJson = previous?.toString()
            val replacement = transform(previous)
            if (previousJson == replacement.toString()) return

            val updated = edit(text, root, path, replacement)
            val temporary = Files.createTempFile(file.parent, ".cli-", ".tmp")
            try {
                Files.writeString(temporary, updated)

                try {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        } finally {
            Files.delete(lock)
        }
    }

    private data class Value(
        val start: Int,
        val end: Int,
        val element: JsonElement,
        val properties: Map<String, Value>?,
    )

    private fun parse(text: String): Value = json.createParser(text).use { parser ->
        require(parser.nextToken() == JsonToken.START_OBJECT) { "Native CLI config must be an object" }

        val root = value(parser)
        require(parser.nextToken() == null) { "Unexpected content after native CLI config" }

        root
    }

    private fun value(parser: JsonParser): Value {
        val start = parser.currentTokenLocation().charOffset.toInt()
        var properties: Map<String, Value>? = null

        val element = when (parser.currentToken()) {
            JsonToken.START_OBJECT -> JsonObject().apply {
                val members = mutableMapOf<String, Value>()

                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    require(parser.currentToken() == JsonToken.FIELD_NAME)
                    val name = parser.currentName()
                    require(parser.nextToken() != null)

                    val child = value(parser)
                    members[name] = child
                    add(name, child.element)
                }

                properties = members
            }

            JsonToken.START_ARRAY -> JsonArray().apply {
                while (parser.nextToken() != JsonToken.END_ARRAY) add(value(parser).element)
            }

            JsonToken.VALUE_STRING -> JsonPrimitive(parser.text)
            JsonToken.VALUE_TRUE, JsonToken.VALUE_FALSE -> JsonPrimitive(parser.booleanValue)
            JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> JsonPrimitive(parser.decimalValue)
            JsonToken.VALUE_NULL -> JsonNull.INSTANCE
            else -> error("Invalid native CLI config value")
        }

        return Value(start, parser.currentLocation().charOffset.toInt(), element, properties)
    }

    private fun find(root: Value, path: List<String>): Value? {
        var current = root

        for (name in path) {
            val properties = requireNotNull(current.properties) { "Config property path must traverse objects" }
            current = properties[name] ?: return null
        }

        return current
    }

    private fun edit(text: String, root: Value, path: List<String>, replacement: JsonElement): String {
        var target = root
        var index = 0

        while (true) {
            val properties = requireNotNull(target.properties) { "Config property path must traverse objects" }
            val name = path[index]
            val previous = properties[name]

            if (previous == null) {
                var nested = replacement

                for (remaining in path.lastIndex downTo index + 1) {
                    val parent = JsonObject()
                    parent.add(path[remaining], nested)
                    nested = parent
                }

                return insert(text, target, "${JsonPrimitive(name)}: $nested", "  ".repeat(index + 1))
            }

            if (index == path.lastIndex) {
                return text.replaceRange(previous.start, previous.end, replacement.toString())
            }

            target = previous
            index++
        }
    }

    private fun insert(text: String, target: Value, property: String, indent: String): String {
        val comma = if (target.properties!!.isEmpty()) "" else ","

        return text.replaceRange(target.start + 1, target.start + 1, "\n$indent$property$comma\n")
    }

    companion object {
        private val json = JsonFactoryBuilder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()
    }
}

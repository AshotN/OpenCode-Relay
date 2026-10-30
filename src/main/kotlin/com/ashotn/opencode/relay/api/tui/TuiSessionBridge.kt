package com.ashotn.opencode.relay.api.tui

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID

/** A private connection to one embedded TUI launch, independent of the shared OpenCode service. */
internal class TuiSessionBridge(
    scope: CoroutineScope,
    private val onSelection: (Selection) -> Unit,
) : Closeable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID().toString()
    private val lock = Any()
    private var connection: Connection? = null
    private var peer: Socket? = null
    private var clientPid: Long? = null
    private var revision = 0L
    private var observed = false
    private var lastSessionId: String? = null

    data class Selection(val sessionId: String?, internal val revision: Long)

    val environment: Map<String, String> = mapOf(
        "RELAY_TUI_BRIDGE_PORT" to server.localPort.toString(),
        "RELAY_TUI_BRIDGE_TOKEN" to token,
    )

    private class Connection {
        val commands = Channel<JsonObject>(Channel.CONFLATED)
        var command = 0L
    }

    private val job = scope.launch(Dispatchers.IO) {
        while (isActive && !server.isClosed) {
            try {
                runInterruptible {
                    server.accept().also { accepted ->
                        synchronized(lock) {
                            peer = accepted
                            if (server.isClosed) accepted.close()
                        }
                    }
                }.use { socket ->
                    try {
                        serve(socket)
                    } finally {
                        synchronized(lock) { peer = null }
                    }
                }
            } catch (_: IOException) {
                // EOF, malformed peers and reconnects never change the IDE's review selection.
            } catch (_: IllegalArgumentException) {
                // Discard invalid JSON/protocol fields without exposing the launch token in logs.
            }
        }
    }

    fun selectSession(sessionId: String): Boolean = synchronized(lock) {
        val current = connection ?: return false
        val next = current.command + 1
        val message = JsonObject().apply {
            addProperty("type", "select")
            addProperty("sessionID", sessionId)
            addProperty("command", next)
        }
        if (!current.commands.trySend(message).isSuccess) return false
        current.command = next
        revision++
        observed = false
        true
    }

    fun discardPendingSelections() = synchronized(lock) {
        revision++
        observed = true
    }

    fun isCurrent(selection: Selection): Boolean = synchronized(lock) { selection.revision == revision }

    private suspend fun serve(socket: Socket) = coroutineScope {
        socket.soTimeout = 3000
        val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
        val hello = runInterruptible { readMessage(reader) } ?: return@coroutineScope
        val offeredToken = string(hello, "token")
        if (!MessageDigest.isEqual(token.toByteArray(), offeredToken.toByteArray())) return@coroutineScope

        val pid = number(hello, "pid")
        require(pid > 0)

        // Native session shells inherit launch ENV. A nested TUI must not take over this launch's bridge.
        if (clientPid != null && clientPid != pid) return@coroutineScope

        clientPid = pid
        socket.soTimeout = 0
        val current = Connection()
        synchronized(lock) { connection = current }
        val sender = launch(Dispatchers.IO) {
            socket.use { socket ->
                val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                for (message in current.commands) runInterruptible {
                    writer.write(message.toString())
                    writer.newLine()
                    writer.flush()
                }
            }
        }

        try {
            runInterruptible {
                while (true) {
                    val message = readMessage(reader) ?: break
                    val type = string(message, "type")
                    require(type in setOf("home", "session", "plugin"))
                    val applied = number(message, "command")
                    require(applied >= 0)
                    val sessionId = if (type == "session") {
                        string(message, "sessionID").also {
                            require(it.isNotBlank())
                        }
                    } else null
                    synchronized(lock) {
                        if (type != "plugin" && applied >= current.command && (!observed || lastSessionId != sessionId)) {
                            observed = true
                            lastSessionId = sessionId
                            onSelection(Selection(sessionId, ++revision))
                        }
                    }
                }
            }
        } finally {
            synchronized(lock) { if (connection === current) connection = null }
            current.commands.close()
            socket.close()
            sender.cancel()
        }
    }

    private fun readMessage(reader: BufferedReader): JsonObject? {
        val line = StringBuilder()
        while (true) {
            val char = reader.read()
            if (char == -1) return null
            if (char == '\n'.code) {
                val parsed = try {
                    JsonParser.parseString(line.toString())
                } catch (_: JsonParseException) {
                    throw IllegalArgumentException("Invalid bridge JSON")
                }
                require(parsed.isJsonObject) { "Invalid bridge message" }
                return parsed.asJsonObject
            }
            require(line.length < 8192) { "Oversized bridge message" }
            line.append(char.toChar())
        }
    }

    private fun string(message: JsonObject, name: String): String {
        val value = message.get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun number(message: JsonObject, name: String): Long {
        val value = message.get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return requireNotNull(value.asString.toLongOrNull())
    }

    override fun close() {
        server.close()
        synchronized(lock) {
            revision++
            peer?.close()
        }
        job.cancel()
    }
}

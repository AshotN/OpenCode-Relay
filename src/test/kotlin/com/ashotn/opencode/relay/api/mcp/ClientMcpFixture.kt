package com.ashotn.opencode.relay.api.mcp

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Minimal native-side WebSocket peer; exercises the production JDK WebSocket client on the wire. */
internal class ClientMcpFixture : AutoCloseable {
    private val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    private val threads = Executors.newCachedThreadPool()
    val peers = CopyOnWriteArrayList<Peer>()
    val requests = CopyOnWriteArrayList<String>()
    @Volatile
    var documents = "[]"
    val port get() = server.localPort
    fun connection(directory: String = "/work/project +#?&/Café") =
        OpenCodeConnection(URI("http://127.0.0.1:$port"), port.toLong(), "2.1.4", directory, "Basic fixture")

    init {
        threads.submit {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                threads.submit { socket.use { serve(it) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        fun line(): String {
            val text = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte == -1 || byte == 10) return text.toString().trimEnd('\r')
                text.append(byte.toChar())
            }
        }

        val request = line()
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
        }
        requests.add("$request ${headers["authorization"]}")
        val output = DataOutputStream(socket.getOutputStream())
        if (!request.contains("/api/experimental/client-mcp?")) {
            val bytes = documents.toByteArray()
            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            output.write(bytes); output.flush()
            return
        }
        val key = headers.getValue("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(key.toByteArray()))
        output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        output.flush()
        val peer = Peer(socket, output)
        peers.add(peer)
        try {
            peer.send("""{"jsonrpc":"2.0","id":"init","method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"native-fixture","version":"1"}}}""")
            while (true) {
                val opcode = input.readUnsignedByte() and 15
                val lengthByte = input.readUnsignedByte()
                val size = when (val length = lengthByte and 127) {
                    126 -> input.readUnsignedShort()
                    127 -> input.readLong().toInt()
                    else -> length
                }
                val mask = if (lengthByte and 128 != 0) ByteArray(4).also(input::readFully) else null
                val bytes = ByteArray(size).also(input::readFully)
                if (mask != null) for (i in bytes.indices) bytes[i] =
                    (bytes[i].toInt() xor mask[i % 4].toInt()).toByte()
                if (opcode == 8) break
                if (opcode != 1) continue
                val message = JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
                when (message.get("id")?.asString) {
                    "init" -> {
                        peer.send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
                        peer.send("""{"jsonrpc":"2.0","id":"catalog","method":"tools/list","params":{}}""")
                    }

                    "catalog" -> {
                        peer.catalog = message; peer.ready.countDown()
                    }

                    else -> peer.received.add(message)
                }
            }
        } catch (_: Exception) {
            // Socket closure is the bridge's lifetime signal.
        } finally {
            peer.closed = true
        }
    }

    internal class Peer(private val socket: Socket, private val output: DataOutputStream) {
        val ready = CountDownLatch(1)
        val received = LinkedBlockingQueue<JsonObject>()
        @Volatile
        var closed = false
        @Volatile
        var catalog: JsonObject? = null
        @Synchronized
        fun send(text: String) {
            val bytes = text.toByteArray()
            output.writeByte(0x81)
            if (bytes.size < 126) output.writeByte(bytes.size)
            else {
                output.writeByte(126); output.writeShort(bytes.size)
            }
            output.write(bytes); output.flush()
        }

        fun next(): JsonObject = checkNotNull(received.poll(5, TimeUnit.SECONDS)) { "No forwarded MCP message" }
        fun close() {
            socket.close()
        }
    }

    override fun close() {
        server.close()
        peers.forEach { it.close() }
        threads.shutdownNow()
    }
}

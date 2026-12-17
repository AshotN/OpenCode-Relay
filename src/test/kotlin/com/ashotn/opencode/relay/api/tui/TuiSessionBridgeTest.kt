package com.ashotn.opencode.relay.api.tui

import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Test
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TuiSessionBridgeTest {
    @Test
    fun `only the original TUI can update selection after navigation and reconnect`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val selections = LinkedBlockingQueue<TuiSessionBridge.Selection>()
        val bridge = TuiSessionBridge(scope) { selections.put(it) }
        val port = bridge.environment.getValue("RELAY_TUI_BRIDGE_PORT").toInt()
        val token = bridge.environment.getValue("RELAY_TUI_BRIDGE_TOKEN")
        fun connect() = Socket("127.0.0.1", port).apply { soTimeout = 5000 }
        fun Socket.send(message: String) {
            getOutputStream().write("$message\n".toByteArray())
            getOutputStream().flush()
        }

        fun Socket.hello(pid: Int = 123, secret: String = token) = send("""{"token":"$secret","pid":$pid}""")
        try {
            connect().use { socket ->
                socket.hello(secret = "wrong-launch")
                assertEquals(-1, socket.getInputStream().read())
            }
            connect().use { socket ->
                socket.hello()
                socket.send("""{"type":"session","sessionID":"first","command":0}""")
                val first = assertNotNull(selections.poll(5, TimeUnit.SECONDS))
                assertEquals("first", first.sessionId)
                assertTrue(bridge.isCurrent(first))
                assertTrue(bridge.selectSession("second"))
                assertFalse(bridge.isCurrent(first))
                val command = JsonParser.parseString(socket.getInputStream().bufferedReader().readLine()).asJsonObject
                assertEquals("second", command.get("sessionID").asString)
                assertEquals(1L, command.get("command").asLong)
                socket.send("""{"type":"session","sessionID":"stale-first","command":0}""")
                socket.send("""{"type":"plugin","command":1}""")
                socket.send("""{"type":"session","sessionID":"second","command":1}""")
                socket.send("""{"type":"session","sessionID":"second","command":1}""")
                socket.send("""{"type":"home","command":1}""")
                assertEquals("second", selections.poll(5, TimeUnit.SECONDS)?.sessionId)
                assertEquals(null, assertNotNull(selections.poll(5, TimeUnit.SECONDS)).sessionId)
            }
            connect().use { socket ->
                socket.hello(pid = 456)
                assertEquals(-1, socket.getInputStream().read())
            }
            connect().use { socket ->
                socket.hello()
                socket.send("""{"type":"session","sessionID":"reconnected","command":0}""")
                assertEquals("reconnected", selections.poll(5, TimeUnit.SECONDS)?.sessionId)
                bridge.close()
                assertEquals(-1, socket.getInputStream().read())
            }
        } finally {
            bridge.close()
            scope.cancel()
        }
    }
}

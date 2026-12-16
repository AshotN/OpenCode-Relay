package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.withTestServer
import org.junit.Test
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class SessionEditingTurnTest {
    @Test
    fun `finds the last edit beyond a page of assistant messages`() {
        withTestServer { server, port ->
            server.createContext("/api/session/selected") { exchange ->
                val body = when (exchange.requestURI.rawQuery) {
                    "order=desc&limit=50" -> page("ty", "older /+")
                    "cursor=older%20%2F%2B&limit=50" ->
                        """{"data":[{"id":"assistant","type":"assistant"}],"cursor":{"next":"next"}}"""
                    "cursor=next&limit=50" -> page("edit", null)
                    "from=ty&to=ty" -> """{"data":[]}"""
                    "from=edit&to=edit" -> changes
                    else -> error("Unexpected request: ${exchange.requestURI}")
                }.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }

            val result = SessionApiClient().fetchLatestEditingTurn(connection(port), "selected", null)
            val edit = SessionFileChange("binary.png", "", 0, 0, SessionFileStatus.MODIFIED)
            assertEquals(ApiResult.Success(SessionEditingTurn(SessionTurnAnchor("ty", "edit"), listOf(edit))), result)
        }
    }

    @Test
    fun `native empty page with null cursors terminates the editing turn search`() {
        withTestServer { server, port ->
            val requests = CopyOnWriteArrayList<String>()
            server.createContext("/api/session/selected") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty()
                requests.add(query)
                val body = when (query) {
                    "order=desc&limit=50" -> page("ty", "past-end")
                    "cursor=past-end&limit=50" ->
                        """{"data":[],"cursor":{"previous":null,"next":null}}"""
                    else -> """{"data":[]}"""
                }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            val result = SessionApiClient().fetchLatestEditingTurn(connection(port), "selected", null)
            val empty = SessionEditingTurn(SessionTurnAnchor("ty", null), emptyList())
            assertEquals(ApiResult.Success(empty), result)
            assertEquals(listOf("order=desc&limit=50", "from=ty&to=ty", "cursor=past-end&limit=50"), requests)
        }
    }

    @Test
    fun `location switches stop old editing anchors even after returning to the same directory`() {
        withTestServer { server, port ->
            val requests = CopyOnWriteArrayList<String>()
            val transcript = """{"data":[
                {"id":"new","type":"user"},
                {"id":"msg_a","type":"location-switched","location":{"directory":"/project"}},
                {"id":"msg_z","type":"user"}
            ],"cursor":{"next":"older"}}"""
            server.createContext("/api/session/selected") { exchange ->
                requests.add(exchange.requestURI.rawQuery)
                val body = if (exchange.requestURI.path.endsWith("/message")) transcript
                else if (exchange.requestURI.rawQuery == "from=new&to=new") """{"data":[]}"""
                else changes
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }

            val old = SessionTurnAnchor("new", "msg_z")
            val result = SessionApiClient().fetchLatestEditingTurn(connection(port), "selected", old)
            assertEquals(ApiResult.Success(SessionEditingTurn(SessionTurnAnchor("new", null), emptyList())), result)
            assertEquals(listOf("order=desc&limit=50", "from=new&to=new"), requests)
        }
    }

    private fun page(id: String, next: String?) =
        """{"data":[{"id":"$id","type":"user"}],"cursor":{${if (next == null) "" else "\"next\":\"$next\""}}}"""

    private fun connection(port: Int) = OpenCodeConnection(URI("http://127.0.0.1:$port"), 123, "2.1.4", "/project", null)

    private val changes = """{"data":[{"file":"binary.png","patch":"","additions":0,"deletions":0,"status":"modified"}]}"""
}

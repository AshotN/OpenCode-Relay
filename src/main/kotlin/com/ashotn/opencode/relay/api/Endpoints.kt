package com.ashotn.opencode.relay.api

import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.HttpMethod
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal object Endpoints {
    fun info(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/info")

    fun pairBrowser(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/pair")

    fun events(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/event")

    fun relayGuidance(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.POST,
        withQuery("/api/rpc/opencode-relay/setGuidance", "location[directory]" to directory),
    )

    fun createSession(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/session")

    fun renameSession(sessionId: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.PATCH,
        "/api/session/${URLEncoder.encode(sessionId, StandardCharsets.UTF_8).replace("+", "%20")}",
    )

    fun deleteSession(sessionId: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.DELETE,
        "/api/session/${URLEncoder.encode(sessionId, StandardCharsets.UTF_8).replace("+", "%20")}",
    )

    fun sessionDiff(sessionId: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        "/api/session/${encode(sessionId)}/diff",
    )

    fun sessionDiff(sessionId: String, from: String, to: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        withQuery(sessionDiff(sessionId).path, "from" to from, "to" to to),
    )

    fun sessionUserMessage(sessionId: String, latest: Boolean): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        withQuery(
            "/api/session/${encode(sessionId)}/message",
            "type" to "user",
            "order" to if (latest) "desc" else "asc",
            "limit" to "1",
        ),
    )

    fun sessionUserMessages(sessionId: String, cursor: String?, limit: Int): ApiEndpoint {
        val position = if (cursor == null) "order" to "desc" else "cursor" to cursor
        return ApiEndpoint(
            HttpMethod.GET,
            withQuery(
                "/api/session/${encode(sessionId)}/message",
                "type" to "user",
                position,
                "limit" to limit.toString(),
            ),
        )
    }

    // shortcut: latest 50 sessions only; add pagination when older sessions are needed.
    fun sessions(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        withQuery("/api/session", "directory" to directory, "limit" to "50", "order" to "desc"),
    )

    // shortcut: manual query encoding for SDK 253; replace with bundled Ktor's URL builder when minimum IDE reaches 262.
    private fun withQuery(path: String, vararg parameters: Pair<String, String>): String =
        parameters.joinToString(separator = "&", prefix = "$path?") { (name, value) ->
            "${encode(name)}=${encode(value)}"
        }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
}

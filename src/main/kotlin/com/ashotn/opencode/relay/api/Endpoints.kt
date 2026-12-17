package com.ashotn.opencode.relay.api

import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.HttpMethod
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal object Endpoints {
    fun info(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/info")

    fun pairBrowser(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/pair")

    fun events(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/event")

    fun reloadLocations(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/location/reload")

    fun config(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET, withQuery("/api/config", "location[directory]" to directory),
    )

    fun clientMcp(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET, withQuery("/api/experimental/client-mcp", "location[directory]" to directory, "name" to "relay_jetbrains"),
    )

    fun relayGuidance(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.POST,
        withQuery("/api/rpc/opencode-relay/setGuidance", "location[directory]" to directory),
    )

    fun relayGitCheck(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.POST,
        withQuery("/api/rpc/opencode-relay/checkGit", "location[directory]" to directory),
    )

    fun createSession(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/session")

    fun activeSessions(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/session/active")

    fun getSession(sessionId: String): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/session/${encode(sessionId)}")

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

    fun sessionMessages(
        sessionId: String,
        type: String?,
        limit: Int,
        cursor: String? = null,
        order: String = "desc",
    ): ApiEndpoint {
        val position = if (cursor == null) "order" to order else "cursor" to cursor
        return ApiEndpoint(
            HttpMethod.GET,
            withQuery(
                "/api/session/${encode(sessionId)}/message",
                "type" to type,
                position,
                "limit" to limit.toString(),
            ),
        )
    }

    // shortcut: latest 50 roots only; add pagination when older roots are needed.
    fun sessions(directory: String?): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        withQuery("/api/session", "directory" to directory, "parentID" to "null", "limit" to "50", "order" to "desc"),
    )

    fun childSessions(directory: String?, parentId: String, limit: Int, cursor: String? = null): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        withQuery(
            "/api/session",
            "directory" to directory,
            "parentID" to parentId,
            "limit" to limit.toString(),
            if (cursor == null) "order" to "desc" else "cursor" to cursor,
        ),
    )

    // shortcut: manual query encoding for SDK 253; replace with bundled Ktor's URL builder when minimum IDE reaches 262.
    private fun withQuery(path: String, vararg parameters: Pair<String, String?>): String =
        parameters.filter { it.second != null }.joinToString(separator = "&", prefix = "$path?") { (name, value) ->
            "${encode(name)}=${encode(requireNotNull(value))}"
        }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
}

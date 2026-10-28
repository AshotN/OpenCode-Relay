package com.ashotn.opencode.relay.api

import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.HttpMethod
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal object Endpoints {
    fun info(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/info")

    fun createSession(): ApiEndpoint = ApiEndpoint(HttpMethod.POST, "/api/session")

    fun renameSession(sessionId: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.PATCH,
        "/api/session/${URLEncoder.encode(sessionId, StandardCharsets.UTF_8).replace("+", "%20")}",
    )

    fun deleteSession(sessionId: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.DELETE,
        "/api/session/${URLEncoder.encode(sessionId, StandardCharsets.UTF_8).replace("+", "%20")}",
    )

    // shortcut: latest 50 sessions only; add pagination when older sessions are needed.
    fun sessions(directory: String): ApiEndpoint = ApiEndpoint(
        HttpMethod.GET,
        "/api/session?directory=${URLEncoder.encode(directory, StandardCharsets.UTF_8)}&limit=50&order=desc",
    )
}

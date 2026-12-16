package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.OpenCodeHttpTransport
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.api.transport.mapJsonObjectResponse
import com.ashotn.opencode.relay.api.transport.withParseContext
import com.google.gson.JsonObject
import java.time.Duration

class SessionApiClient(
    private val transport: OpenCodeHttpTransport = OpenCodeHttpTransport(),
) {
    fun listSessions(connection: OpenCodeConnection, allProjects: Boolean = false): ApiResult<List<SessionListItem>> {
        val endpoint = Endpoints.sessions(connection.directory.takeUnless { allProjects })
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid session list") { page ->
            page.sessionItems(parentId = null)
        }
    }

    fun hasChildSessions(connection: OpenCodeConnection, parentId: String, allProjects: Boolean = false): ApiResult<Boolean> {
        val endpoint = Endpoints.childSessions(connection.directory.takeUnless { allProjects }, parentId, limit = 1)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid child session or mismatched scope") { page ->
            page.sessionItems(parentId).isNotEmpty()
        }
    }

    fun listChildSessions(connection: OpenCodeConnection, parentId: String, allProjects: Boolean = false): ApiResult<List<SessionListItem>> {
        val sessions = linkedMapOf<String, SessionListItem>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val endpoint = Endpoints.childSessions(connection.directory.takeUnless { allProjects }, parentId, limit = 50, cursor = cursor)
            val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
            val page = when (val result = parseResponse(response, endpoint, "Invalid child session page or cursor") { envelope ->
                val items = envelope.sessionItems(parentId)
                val next = envelope.nextMessageCursor(cursor)
                require(next == null || cursors.add(next)) { "Repeated session cursor" }
                SessionPage(items, next)
            }) {
                is ApiResult.Failure -> return result
                is ApiResult.Success -> result.value
            }
            for (item in page.items) sessions.putIfAbsent(item.id, item)
            cursor = page.next
        } while (page.items.isNotEmpty() && cursor != null)
        return ApiResult.Success(sessions.values.toList())
    }

    fun getSession(connection: OpenCodeConnection, sessionId: String): ApiResult<SessionListItem> {
        val endpoint = Endpoints.getSession(sessionId)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid session or mismatched id") { envelope ->
            envelope.getAsJsonObject("data").sessionItem().also { require(it.id == sessionId) }
        }
    }

    private data class SessionPage(val items: List<SessionListItem>, val next: String?)

    private fun JsonObject.sessionItems(parentId: String?): List<SessionListItem> {
        val data = getAsJsonArray("data") ?: error("Missing session data")
        return data.map { element ->
            element.asJsonObject.sessionItem().also {
                require(it.parentID == parentId) { "Session belongs to another parent" }
            }
        }
    }

    private fun JsonObject.sessionItem(): SessionListItem {
        val id = requiredString("id").also { require(it.isNotBlank()) }
        val directory = getAsJsonObject("location").requiredString("directory")
        val parentId = optionalString("parentID")?.also { require(it.isNotBlank()) }
        return SessionListItem(id, optionalString("title"), directory, parentID = parentId, agent = optionalString("agent"))
    }

    private fun JsonObject.optionalString(name: String): String? {
        val value = get(name) ?: return null
        return if (value.isJsonNull) null else requiredString(name)
    }

    fun createSession(connection: OpenCodeConnection): ApiResult<SessionListItem> {
        val endpoint = Endpoints.createSession()
        val payload = JsonObject().apply {
            add("location", JsonObject().apply { addProperty("directory", connection.directory) })
        }
        val response =
            transport.post(connection.url.resolve(endpoint.path), connection.authorizationHeader, payload.toString())
        return parseResponse(response, endpoint, "Invalid created session") { envelope ->
            envelope.getAsJsonObject("data").sessionItem()
        }
    }

    fun listActiveSessions(connection: OpenCodeConnection): ApiResult<Set<String>> {
        val endpoint = Endpoints.activeSessions()
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid active session data") { envelope ->
            val data = envelope.getAsJsonObject("data") ?: error("Missing active sessions")
            data.entrySet().map { (id, value) ->
                require(id.isNotBlank() && value.asJsonObject.requiredString("type") == "running")
                id
            }.toSet()
        }
    }

    fun renameSession(connection: OpenCodeConnection, sessionId: String, title: String): ApiResult<Unit> {
        val endpoint = Endpoints.renameSession(sessionId)
        val payload = JsonObject().apply { addProperty("title", title) }
        return transport.patch(
            connection.url.resolve(endpoint.path), connection.authorizationHeader, payload.toString(),
            // Empty titles request model-based generation, which native awaits before returning.
            timeout = if (title.isEmpty()) Duration.ofSeconds(60) else null,
        )
            .map { }
    }

    fun deleteSession(connection: OpenCodeConnection, sessionId: String): ApiResult<Unit> {
        val endpoint = Endpoints.deleteSession(sessionId)
        return transport.delete(connection.url.resolve(endpoint.path), connection.authorizationHeader).map { }
    }

    fun fetchSessionChanges(
        connection: OpenCodeConnection,
        sessionId: String,
        scope: SessionChangeScope = SessionChangeScope.LATEST_TURN,
    ): ApiResult<List<SessionFileChange>> {
        val endpoint = when (scope) {
            SessionChangeScope.LATEST_TURN -> Endpoints.sessionDiff(sessionId)
            SessionChangeScope.WHOLE_SESSION -> {
                val from = when (val result = fetchUserMessageAnchor(connection, sessionId, latest = false)) {
                    is ApiResult.Failure -> return result
                    is ApiResult.Success -> result.value ?: return ApiResult.Success(emptyList())
                }
                val to = when (val result = fetchUserMessageAnchor(connection, sessionId, latest = true)) {
                    is ApiResult.Failure -> return result
                    is ApiResult.Success -> result.value ?: return ApiResult.Success(emptyList())
                }
                Endpoints.sessionDiff(sessionId, from, to)
            }
        }
        return fetchChanges(connection, endpoint)
    }

    internal fun fetchLatestEditingTurn(
        connection: OpenCodeConnection,
        sessionId: String,
        cached: SessionTurnAnchor?,
    ): ApiResult<SessionEditingTurn> {
        var page = when (val result = fetchUserMessages(connection, sessionId, null)) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        var latest: String? = null
        var previous = cached
        while (true) {
            for (id in page.ids) {
                if (latest == null) latest = id
                val changes = when (val result = fetchChanges(connection, Endpoints.sessionDiff(sessionId, id, id))) {
                    is ApiResult.Failure -> return result
                    is ApiResult.Success -> result.value
                }
                if (changes.isNotEmpty()) {
                    return ApiResult.Success(SessionEditingTurn(SessionTurnAnchor(latest, id), changes))
                }
                val remembered = previous ?: continue
                if (id != remembered.latestMessageId) continue

                val editing = remembered.editingMessageId
                previous = null
                if (editing == null) {
                    return ApiResult.Success(SessionEditingTurn(SessionTurnAnchor(latest, null), emptyList()))
                }
                if (editing == id) continue // The previously editing turn now has an empty net diff.
                // Only skip cached empty turns when the editing anchor is before the same location boundary.
                if (editing !in page.ids) continue
                when (val result = fetchChanges(connection, Endpoints.sessionDiff(sessionId, editing, editing))) {
                    is ApiResult.Success -> if (result.value.isNotEmpty()) {
                        return ApiResult.Success(SessionEditingTurn(SessionTurnAnchor(latest, editing), result.value))
                    }

                    is ApiResult.Failure -> {
                        // Native history mutations can remove an anchor; rediscover it from the current history.
                        if ((result.error as? ApiError.HttpError)?.statusCode != 404) return result
                    }
                }
            }
            if (page.locationBoundary || page.empty) break
            val cursor = page.next ?: break
            page = when (val result = fetchUserMessages(connection, sessionId, cursor)) {
                is ApiResult.Failure -> return result
                is ApiResult.Success -> result.value
            }
            if (page.empty) break
        }
        return ApiResult.Success(SessionEditingTurn(latest?.let { SessionTurnAnchor(it, null) }, emptyList()))
    }

    private data class UserMessagePage(
        val ids: List<String>,
        val next: String?,
        val locationBoundary: Boolean,
        val empty: Boolean,
    )

    private fun fetchUserMessages(
        connection: OpenCodeConnection,
        sessionId: String,
        cursor: String?,
    ): ApiResult<UserMessagePage> {
        // User-only pages hide moves; transcript order is the only reliable location boundary.
        val endpoint = Endpoints.sessionMessages(sessionId, null, 50, cursor)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid user message page") { envelope ->
            val data = envelope.getAsJsonArray("data") ?: error("Missing message data")
            val messages = data.map { element ->
                val message = element.asJsonObject
                message.requiredString("type") to message
            }
            val current = messages.takeWhile { it.first != "location-switched" }
            val users = current.filter { it.first == "user" }.map { (_, message) ->
                message.requiredString("id").also { require(it.isNotBlank()) }
            }
            UserMessagePage(users, envelope.nextMessageCursor(cursor), current.size != messages.size, data.isEmpty)
        }
    }

    private fun fetchChanges(
        connection: OpenCodeConnection,
        endpoint: ApiEndpoint
    ): ApiResult<List<SessionFileChange>> {
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid session diff data") { envelope ->
            val data = envelope.getAsJsonArray("data") ?: error("Missing diff data")
            data.map { element ->
                val item = element.asJsonObject
                SessionFileChange(
                    file = item.requiredString("file").also { require(it.isNotBlank()) },
                    patch = item.requiredString("patch"),
                    additions = item.nonNegativeInt("additions"),
                    deletions = item.nonNegativeInt("deletions"),
                    status = when (item.requiredString("status")) {
                        "added" -> SessionFileStatus.ADDED
                        "deleted" -> SessionFileStatus.DELETED
                        "modified" -> SessionFileStatus.MODIFIED
                        else -> error("Invalid file status")
                    },
                )
            }
        }
    }

    private fun fetchUserMessageAnchor(
        connection: OpenCodeConnection,
        sessionId: String,
        latest: Boolean,
    ): ApiResult<String?> {
        val endpoint = Endpoints.sessionMessages(sessionId, "user", 1, order = if (latest) "desc" else "asc")
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid user message anchor") { envelope ->
            val data = envelope.getAsJsonArray("data") ?: error("Missing message data")
            val message = data.firstOrNull()?.asJsonObject
            if (message == null) {
                null
            } else {
                require(message.requiredString("type") == "user")
                message.requiredString("id").also { require(it.isNotBlank()) }
            }
        }
    }

    private fun <T> parseResponse(
        response: ApiResult<String?>,
        endpoint: ApiEndpoint,
        errorMessage: String,
        parse: (JsonObject) -> T,
    ): ApiResult<T> {
        return transport.mapJsonObjectResponse(response) { envelope ->
            try {
                ApiResult.Success(parse(envelope))
            } catch (_: RuntimeException) {
                ApiResult.Failure(ApiError.ParseError(errorMessage))
            }
        }.withParseContext(endpoint)
    }

    private fun JsonObject.nextMessageCursor(current: String?): String? {
        val pagination = getAsJsonObject("cursor") ?: error("Missing message cursor")
        val next = pagination.get("next") ?: return null
        if (next.isJsonNull) return null
        return pagination.requiredString("next").also { require(it.isNotBlank() && it != current) }
    }

    private fun JsonObject.requiredString(name: String): String {
        val value = get(name) ?: error("Missing $name")
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun JsonObject.nonNegativeInt(name: String): Int {
        val value = get(name) ?: error("Missing $name")
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asBigDecimal.intValueExact().also { require(it >= 0) }
    }
}

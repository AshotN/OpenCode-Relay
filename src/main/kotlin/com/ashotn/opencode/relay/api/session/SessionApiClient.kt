package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.OpenCodeHttpTransport
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.api.transport.mapJsonArrayResponse
import com.ashotn.opencode.relay.api.transport.mapJsonObjectResponse
import com.ashotn.opencode.relay.api.transport.parseBooleanResponse
import com.ashotn.opencode.relay.api.transport.withParseContext
import com.ashotn.opencode.relay.ipc.PatchDiffTextParser
import com.ashotn.opencode.relay.ipc.SessionDiffStatus
import com.ashotn.opencode.relay.util.getIntOrNull
import com.ashotn.opencode.relay.util.getObjectOrNull
import com.ashotn.opencode.relay.util.getStringOrNull
import com.ashotn.opencode.relay.util.pathsEqual
import com.ashotn.opencode.relay.util.toAbsolutePath
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.Duration

class SessionApiClient(
    private val transport: OpenCodeHttpTransport = OpenCodeHttpTransport(),
) {
    data class CreatedSession(
        val sessionId: String,
    )

    data class FileDiffPreview(
        val before: String,
        val after: String,
    )

    data class SessionMessageDiffSummary(
        val messageId: String?,
        val role: String?,
        val files: List<String>,
    )

    fun listSessions(connection: OpenCodeConnection): ApiResult<List<SessionListItem>> {
        val endpoint = Endpoints.sessions(connection.directory)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid session list") { page ->
            page.sessionItems(parentId = null)
        }
    }

    fun hasChildSessions(connection: OpenCodeConnection, parentId: String): ApiResult<Boolean> {
        val endpoint = Endpoints.childSessions(connection.directory, parentId, limit = 1)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid child session or mismatched scope") { page ->
            page.sessionItems(parentId).isNotEmpty()
        }
    }

    fun listChildSessions(connection: OpenCodeConnection, parentId: String): ApiResult<List<SessionListItem>> {
        val sessions = linkedMapOf<String, SessionListItem>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val endpoint = Endpoints.childSessions(connection.directory, parentId, limit = 50, cursor = cursor)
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

    internal fun fetchSessionChangedFiles(
        connection: OpenCodeConnection,
        sessionId: String,
    ): ApiResult<Map<String, Set<String>?>> {
        val files = mutableMapOf<String, Set<String>?>()
        var cursor: String? = null
        do {
            val endpoint = Endpoints.sessionMessages(sessionId, "assistant", 50, cursor)
            val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
            val result = parseResponse(response, endpoint, "Invalid assistant snapshot files") { envelope ->
                val data = envelope.getAsJsonArray("data") ?: error("Missing assistant messages")
                val pageFiles = data.associate { element ->
                    val message = element.asJsonObject
                    require(message.requiredString("type") == "assistant")
                    val id = message.requiredString("id").also { require(it.isNotBlank()) }
                    id to message.get("snapshot")?.asJsonObject?.get("files").snapshotFilePaths()
                }
                pageFiles to envelope.nextMessageCursor(cursor)
            }
            val (pageFiles, next) = when (result) {
                is ApiResult.Failure -> return result
                is ApiResult.Success -> result.value
            }
            files.putAll(pageFiles)
            cursor = next
        } while (cursor != null)
        return ApiResult.Success(files)
    }

    internal fun fetchLatestEditingTurn(
        connection: OpenCodeConnection,
        sessionId: String,
        cached: SessionTurnAnchor?,
    ): ApiResult<SessionEditingTurn> {
        var page = when (val result = fetchUserMessages(connection, sessionId, null, 1)) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value
        }
        val latest = page.ids.firstOrNull() ?: return ApiResult.Success(SessionEditingTurn(null, emptyList()))
        var previous = cached
        while (true) {
            for (id in page.ids) {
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
            val cursor = page.next ?: break
            page = when (val result = fetchUserMessages(connection, sessionId, cursor, 50)) {
                is ApiResult.Failure -> return result
                is ApiResult.Success -> result.value
            }
            if (page.ids.isEmpty()) break
        }
        return ApiResult.Success(SessionEditingTurn(SessionTurnAnchor(latest, null), emptyList()))
    }

    private data class UserMessagePage(val ids: List<String>, val next: String?)

    private fun fetchUserMessages(
        connection: OpenCodeConnection,
        sessionId: String,
        cursor: String?,
        limit: Int,
    ): ApiResult<UserMessagePage> {
        val endpoint = Endpoints.sessionMessages(sessionId, "user", limit, cursor)
        val response = transport.get(connection.url.resolve(endpoint.path), connection.authorizationHeader)
        return parseResponse(response, endpoint, "Invalid user message page") { envelope ->
            val data = envelope.getAsJsonArray("data") ?: error("Missing message data")
            val ids = data.map { element ->
                val message = element.asJsonObject
                require(message.requiredString("type") == "user")
                message.requiredString("id").also { require(it.isNotBlank()) }
            }
            UserMessagePage(ids, envelope.nextMessageCursor(cursor))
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

    fun createSession(port: Int): ApiResult<CreatedSession> {
        val endpoint = SessionEndpoints.create()
        val response = transport.post(port = port, path = endpoint.path, payload = JsonObject().toString())
        return transport.mapJsonObjectResponse(response) { sessionObj ->
            val id = sessionObj.getStringOrNull("id")
            if (id.isNullOrBlank()) {
                ApiResult.Failure(ApiError.ParseError("Session create response is missing id"))
            } else {
                ApiResult.Success(CreatedSession(id))
            }
        }.withParseContext(endpoint)
    }

    fun promptTextAsync(
        port: Int,
        sessionId: String,
        providerId: String,
        modelId: String,
        text: String,
    ): ApiResult<Unit> {
        val endpoint = SessionEndpoints.promptAsync(sessionId)
        val parts = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", text)
            })
        }
        val payload = JsonObject().apply {
            add("model", JsonObject().apply {
                addProperty("providerID", providerId)
                addProperty("modelID", modelId)
            })
            add("parts", parts)
        }
        val response = transport.post(
            port = port,
            path = endpoint.path,
            payload = payload.toString(),
        )
        return when (response) {
            is ApiResult.Failure -> response
            is ApiResult.Success -> ApiResult.Success(Unit)
        }.withParseContext(endpoint)
    }

    fun fetchSessionDiffSnapshot(
        port: Int,
        sessionId: String,
        messageId: String? = null,
    ): ApiResult<SessionDiffSnapshot> {
        if (messageId == null) {
            return fetchSessionMessageDiffSnapshot(port, sessionId)
        }

        val endpoint = SessionEndpoints.diff(sessionId, messageId)
        return when (val response = transport.get(port = port, path = endpoint.path)) {
            is ApiResult.Failure -> response
            is ApiResult.Success -> {
                val body = response.value
                if (body.isNullOrBlank()) {
                    ApiResult.Success(SessionDiffSnapshot(sessionId, emptyList()))
                } else {
                    transport.mapJsonArrayResponse(ApiResult.Success(body)) { diffArray ->
                        val files =
                            diffArray.mapNotNull { element -> parseSessionDiffFile(element.asJsonObjectOrNull()) }
                        ApiResult.Success(SessionDiffSnapshot(sessionId, files))
                    }.withParseContext(endpoint)
                }
            }
        }
    }

    fun fetchSessionMessageDiffSnapshot(port: Int, sessionId: String): ApiResult<SessionDiffSnapshot> {
        return when (val refsResult = fetchSessionMessageDiffRefs(port, sessionId)) {
            is ApiResult.Failure -> refsResult
            is ApiResult.Success -> {
                val messageIds = refsResult.value
                if (messageIds.isEmpty()) return ApiResult.Success(SessionDiffSnapshot(sessionId, emptyList()))

                val mergedFilesByPath = linkedMapOf<String, SessionDiffFile>()
                for (messageId in messageIds) {
                    when (val diffResult = fetchSessionDiffSnapshot(port, sessionId, messageId)) {
                        is ApiResult.Failure -> return diffResult
                        is ApiResult.Success -> mergeDiffFiles(mergedFilesByPath, diffResult.value.files)
                    }
                }
                ApiResult.Success(SessionDiffSnapshot(sessionId, mergedFilesByPath.values.toList()))
            }
        }
    }

    fun fetchFileDiffPreview(
        port: Int,
        sessionId: String,
        projectBase: String,
        absFilePath: String
    ): ApiResult<FileDiffPreview?> {
        return when (val snapshot = fetchSessionDiffSnapshot(port, sessionId)) {
            is ApiResult.Failure -> snapshot
            is ApiResult.Success -> {
                val match = snapshot.value.files.firstOrNull { diffFile ->
                    pathsEqual(projectBase, toAbsolutePath(projectBase, diffFile.file), absFilePath)
                } ?: return ApiResult.Success(null)

                ApiResult.Success(FileDiffPreview(before = match.before, after = match.after))
            }
        }
    }

    private fun fetchSessionMessageDiffRefs(port: Int, sessionId: String): ApiResult<List<String>> {
        return when (val summariesResult = fetchSessionMessageDiffSummaries(port, sessionId)) {
            is ApiResult.Failure -> summariesResult
            is ApiResult.Success -> ApiResult.Success(
                summariesResult.value.mapNotNull { summary ->
                    summary.messageId?.takeIf { summary.role == "user" && summary.files.isNotEmpty() }
                },
            )
        }
    }

    fun fetchSessionMessageDiffSummaries(port: Int, sessionId: String): ApiResult<List<SessionMessageDiffSummary>> {
        val endpoint = SessionEndpoints.messages(sessionId)
        val response = transport.get(port = port, path = endpoint.path)
        return transport.mapJsonArrayResponse(response) { messagesArray ->
            val summaries = messagesArray.mapNotNull { element ->
                val messageObj = element.asJsonObjectOrNull() ?: return@mapNotNull null
                val info = messageObj.getObjectOrNull("info") ?: return@mapNotNull null
                parseMessageDiffSummary(info)
            }
            ApiResult.Success(summaries)
        }.withParseContext(endpoint)
    }

    private fun parseMessageDiffSummary(info: JsonObject): SessionMessageDiffSummary? {
        val diffs = info.getObjectOrNull("summary")
            ?.get("diffs")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return null
        val files = diffs.mapNotNull { diffElement ->
            diffElement.asJsonObjectOrNull()?.getStringOrNull("file")
        }
        if (files.isEmpty()) return null
        return SessionMessageDiffSummary(
            messageId = info.getStringOrNull("id"),
            role = info.getStringOrNull("role"),
            files = files,
        )
    }

    private fun parseSessionDiffFile(obj: JsonObject?): SessionDiffFile? {
        if (obj == null) return null
        val file = obj.getStringOrNull("file") ?: return null
        val diffText = PatchDiffTextParser.parse(obj)
        val additions = obj.getIntOrNull("additions") ?: 0
        val deletions = obj.getIntOrNull("deletions") ?: 0
        val status = SessionDiffStatus.fromWire(obj.getStringOrNull("status") ?: "unknown")

        return SessionDiffFile(
            file = file,
            before = diffText.before,
            after = diffText.after,
            additions = additions,
            deletions = deletions,
            status = status,
        )
    }

    private fun mergeDiffFiles(
        mergedFilesByPath: MutableMap<String, SessionDiffFile>,
        files: List<SessionDiffFile>,
    ) {
        for (file in files) {
            val existing = mergedFilesByPath[file.file]
            if (existing == null) {
                mergedFilesByPath[file.file] = file
                continue
            }
            mergedFilesByPath[file.file] = existing.copy(
                after = file.after,
                additions = existing.additions + file.additions,
                deletions = existing.deletions + file.deletions,
                status = mergeStatus(existing.status, file.status),
            )
        }
    }

    // Build one final status from multiple message diffs for the same file.
    // Example: ADDED in turn 1 + MODIFIED in turn 2 should still show as ADDED.
    private fun mergeStatus(existing: SessionDiffStatus, next: SessionDiffStatus): SessionDiffStatus = when {
        next == SessionDiffStatus.UNKNOWN -> existing
        existing == SessionDiffStatus.ADDED && next != SessionDiffStatus.DELETED -> SessionDiffStatus.ADDED
        else -> next
    }

    private fun JsonElement?.asJsonObjectOrNull(): JsonObject? =
        this?.takeIf { it.isJsonObject }?.asJsonObject

    fun fetchSessionHierarchy(port: Int): ApiResult<List<Session>> {
        val endpoint = SessionEndpoints.list()
        val response = transport.get(port = port, path = endpoint.path)
        return transport.mapJsonArrayResponse(response) { sessionArray ->
            val sessions = mutableListOf<Session>()
            for (element in sessionArray) {
                if (!element.isJsonObject) continue
                when (val result = parseSession(element.asJsonObject)) {
                    is ApiResult.Failure -> return@mapJsonArrayResponse result
                    is ApiResult.Success -> sessions.add(result.value)
                }
            }
            ApiResult.Success(sessions)
        }.withParseContext(endpoint)
    }

    private fun parseSession(obj: JsonObject): ApiResult<Session> {
        val id = obj.getStringOrNull("id")
        if (id.isNullOrBlank()) {
            return ApiResult.Failure(ApiError.ParseError("Session is missing id"))
        }

        val projectID = obj.getStringOrNull("projectID")
        val directory = obj.getStringOrNull("directory")
        val parentID = obj.getStringOrNull("parentID")
        val title = obj.getStringOrNull("title")
        val version = obj.getStringOrNull("version")

        val timeObj = obj.getObjectOrNull("time")
        val timeCreated = timeObj?.get("created")
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
        val timeUpdated = timeObj?.get("updated")
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
        val timeCompacting = timeObj?.get("compacting")
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asLong }.getOrNull() }
        val sessionTime = SessionTime(created = timeCreated, updated = timeUpdated, compacting = timeCompacting)

        val summaryObj = obj.getObjectOrNull("summary")
        val summary = if (summaryObj != null) {
            val additions = summaryObj.getIntOrNull("additions") ?: 0
            val deletions = summaryObj.getIntOrNull("deletions") ?: 0
            val files = summaryObj.getIntOrNull("files") ?: 0
            val diffsArray = summaryObj.get("diffs")
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
            val diffs = diffsArray?.mapNotNull { diffElement ->
                if (!diffElement.isJsonObject) return@mapNotNull null
                val diffObj = diffElement.asJsonObject
                val file = diffObj.getStringOrNull("file") ?: return@mapNotNull null
                val diffText = PatchDiffTextParser.parse(diffObj)
                FileDiff(
                    file = file,
                    before = diffText.before,
                    after = diffText.after,
                    additions = diffObj.getIntOrNull("additions") ?: 0,
                    deletions = diffObj.getIntOrNull("deletions") ?: 0,
                )
            }
            SessionSummary(additions = additions, deletions = deletions, files = files, diffs = diffs)
        } else {
            null
        }

        val shareObj = obj.getObjectOrNull("share")
        val share = if (shareObj != null) {
            SessionShare(url = shareObj.getStringOrNull("url"))
        } else {
            null
        }

        return ApiResult.Success(
            Session(
                id = id,
                projectID = projectID,
                directory = directory,
                parentID = parentID,
                title = title,
                version = version,
                time = sessionTime,
                summary = summary,
                share = share,
            )
        )
    }

    fun deleteSession(port: Int, sessionId: String): ApiResult<Boolean> {
        val endpoint = SessionEndpoints.delete(sessionId)
        val response = transport.delete(port = port, path = endpoint.path)
        return transport.parseBooleanResponse(response).withParseContext(endpoint)
    }

    fun updateSession(port: Int, sessionId: String, title: String): ApiResult<Session> {
        val endpoint = SessionEndpoints.update(sessionId)
        val payload = JsonObject().apply {
            addProperty("title", title)
        }
        val response = transport.patch(port = port, path = endpoint.path, payload = payload.toString())
        return transport.mapJsonObjectResponse(response) { parseSession(it) }
            .withParseContext(endpoint)
    }

}

internal fun JsonElement?.snapshotFilePaths(): Set<String>? = this?.asJsonArray?.map { path ->
    require(path.isJsonPrimitive && path.asJsonPrimitive.isString && path.asString.isNotBlank())
    path.asString
}?.toSet()

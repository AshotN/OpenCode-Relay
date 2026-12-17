package com.ashotn.opencode.relay.api.session

import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.util.getStringOrNull
import com.google.gson.JsonParser

enum class SessionChangeScope { WHOLE_SESSION, LATEST_TURN }

enum class SessionFileStatus { ADDED, DELETED, MODIFIED }

data class SessionFileChange(
    val file: String, // Native Git-worktree-root-relative path, not connection.directory-relative.
    val patch: String,
    val additions: Int,
    val deletions: Int,
    val status: SessionFileStatus,
)

internal data class SessionTurnAnchor(val latestMessageId: String, val editingMessageId: String?)

internal data class SessionEditingTurn(val anchor: SessionTurnAnchor?, val changes: List<SessionFileChange>)

internal fun ApiError.isCrossLocationDiff(): Boolean {
    if (this !is ApiError.HttpError || statusCode != 400 || body == null) return false
    return try {
        val error = JsonParser.parseString(body).asJsonObject
        error.getStringOrNull("_tag") == "InvalidRequestError" &&
                error.getStringOrNull("message") == "Turn range spans a location change" &&
                error.getStringOrNull("field") == "to"
    } catch (_: RuntimeException) {
        false
    }
}

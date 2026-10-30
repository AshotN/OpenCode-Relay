package com.ashotn.opencode.relay.api.session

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

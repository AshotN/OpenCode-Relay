package com.ashotn.opencode.relay

// Kept for the disconnected V1 UI while its API features are rebuilt.
enum class ServerState {
    UNKNOWN, STARTING, READY, STOPPING, STOPPED, PORT_CONFLICT, AUTH_REQUIRED, RESETTING,
}

fun interface ServerStateListener {
    fun onStateChanged(state: ServerState)
}

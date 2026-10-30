package com.ashotn.opencode.relay.actions

enum class ActionStrings(
    val text: String,
    val description: String,
    val disabledDescription: String,
) {
    OPEN_TERMINAL(
        text = "Open in Terminal",
        description = "Open the OpenCode client in a new terminal window",
        disabledDescription = "Configure an OpenCode V2 executable in settings",
    ),
    OPEN_BROWSER(
        text = "Open in Browser",
        description = "Open the OpenCode web UI in your browser",
        disabledDescription = "Open the OpenCode web UI in your browser",
    ),
    STOP_SERVER(
        text = "Stop OpenCode",
        description = "Stop the OpenCode server",
        disabledDescription = "Stop is available only when OpenCode was launched by this plugin",
    ),
    NEW_SESSION(
        text = "New Session",
        description = "Create a new session",
        disabledDescription = "Create a new session",
    ),
    CLEAR_SELECTED_SESSION(
        text = "Clear Selection",
        description = "Clear the selected session and remove all diff highlights",
        disabledDescription = "No session is currently selected",
    ),
    OPEN_SETTINGS(
        text = "OpenCode Relay Settings",
        description = "Open OpenCode Relay settings",
        disabledDescription = "Open OpenCode Relay settings",
    ),
    SEND_SELECTION(
        text = "Send Selection to OpenCode",
        description = "Append a file reference for the selected lines to OpenCode TUI",
        disabledDescription = "OpenCode must be running to send a selection",
    ),
    SEND_FILE(
        text = "Send File to OpenCode",
        description = "Append a file reference to OpenCode TUI",
        disabledDescription = "OpenCode must be running to send a file",
    ),
    SEND_FOLDER(
        text = "Send Folder to OpenCode",
        description = "Append a folder reference to OpenCode TUI",
        disabledDescription = "OpenCode must be running to send a folder",
    ),
    SEND_PROJECT_VIEW_SELECTION(
        text = "Send Selected Items to OpenCode",
        description = "Append selected file and folder references to OpenCode TUI",
        disabledDescription = "OpenCode must be running to send selected items",
    ),
    RESET_PLUGIN(
        text = "Reset OpenCode Relay",
        description = "Disconnect from the server, reset all plugin state, and reconnect",
        disabledDescription = "Reset is only available when OpenCode is running or starting",
    ),
    MCP_SERVERS(
        text = "MCP Servers",
        description = "View and toggle MCP server connections",
        disabledDescription = "OpenCode must be running to manage MCP servers",
    ),
    DELETE_SESSION(
        text = "Delete Session",
        description = "Delete the selected session",
        disabledDescription = "Select a session to delete it",
    ),
    RENAME_SESSION(
        text = "Rename Session",
        description = "Rename the selected session",
        disabledDescription = "Select a session to rename it",
    ),
}

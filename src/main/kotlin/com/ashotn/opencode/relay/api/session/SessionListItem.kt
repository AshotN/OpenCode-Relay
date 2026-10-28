package com.ashotn.opencode.relay.api.session

data class SessionListItem(
    val id: String,
    val title: String?,
    val directory: String,
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: id
}

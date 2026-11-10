package com.ashotn.opencode.relay.api.session

data class SessionListItem(
    val id: String,
    var title: String?,
    val directory: String,
    var isRunning: Boolean? = null,
) {
    internal var activityUpdatedAt = Long.MIN_VALUE
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: id
}

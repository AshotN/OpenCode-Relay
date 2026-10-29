package com.ashotn.opencode.relay.api.event

import com.google.gson.JsonObject

internal data class OpenCodeEvent(
    val type: String,
    val data: JsonObject,
    val directory: String?,
)

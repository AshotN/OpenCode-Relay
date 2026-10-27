package com.ashotn.opencode.relay.api

import com.ashotn.opencode.relay.api.transport.ApiEndpoint
import com.ashotn.opencode.relay.api.transport.HttpMethod

internal object Endpoints {
    fun info(): ApiEndpoint = ApiEndpoint(HttpMethod.GET, "/api/info")
}

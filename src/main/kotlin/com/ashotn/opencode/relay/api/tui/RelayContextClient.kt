package com.ashotn.opencode.relay.api.tui

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.map
import com.ashotn.opencode.relay.api.transport.OpenCodeHttpTransport
import com.ashotn.opencode.relay.api.transport.mapJsonObjectResponse
import com.ashotn.opencode.relay.api.transport.withParseContext
import com.ashotn.opencode.relay.util.getStringOrNull
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

internal class RelayContextClient(private val transport: OpenCodeHttpTransport = OpenCodeHttpTransport()) {
    fun reloadLocations(connection: OpenCodeConnection): ApiResult<Unit> {
        val endpoint = Endpoints.reloadLocations()
        return transport.post(connection.url.resolve(endpoint.path), connection.authorizationHeader, "").map { }
    }

    fun checkGit(connection: OpenCodeConnection): ApiResult<Boolean> {
        val endpoint = Endpoints.relayGitCheck(connection.directory)
        val response = transport.post(connection.url.resolve(endpoint.path), connection.authorizationHeader, """{"input":null}""")
        return transport.mapJsonObjectResponse(response) { body ->
            val output = body.get("output")
            if (output?.isJsonPrimitive == true && output.asJsonPrimitive.isBoolean) ApiResult.Success(output.asBoolean)
            else ApiResult.Failure(ApiError.ParseError("Invalid Relay Git check response"))
        }.withParseContext(endpoint)
    }

    fun setGuidance(connection: OpenCodeConnection, guidance: String?): ApiResult<Unit> {
        val endpoint = Endpoints.relayGuidance(connection.directory)
        val payload = JsonObject().apply { add("input", guidance?.let(::JsonPrimitive) ?: JsonNull.INSTANCE) }
        val response = transport.post(connection.url.resolve(endpoint.path), connection.authorizationHeader, payload.toString())
        if (guidance == null && response is ApiResult.Failure) {
            val error = response.error
            if (error is ApiError.HttpError && error.statusCode == 400 &&
                (transport.parseJsonObject(error.body) as? ApiResult.Success)?.value?.getStringOrNull("type") == "rpc.unavailable"
            ) return ApiResult.Success(Unit)
        }
        return transport.mapJsonObjectResponse(response) { body ->
            if (body.get("output")?.isJsonNull == true) ApiResult.Success(Unit)
            else ApiResult.Failure(ApiError.ParseError("Invalid Relay context response"))
        }.withParseContext(endpoint)
    }
}

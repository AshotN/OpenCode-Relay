package com.ashotn.opencode.relay.api.transport

import com.google.gson.JsonObject

fun OpenCodeHttpTransport.parseJsonObjectResponse(
    response: ApiResult<String?>,
): ApiResult<JsonObject> = when (response) {
    is ApiResult.Failure -> response
    is ApiResult.Success -> parseJsonObject(response.value)
}

inline fun <R> OpenCodeHttpTransport.mapJsonObjectResponse(
    response: ApiResult<String?>,
    transform: (JsonObject) -> ApiResult<R>,
): ApiResult<R> = parseJsonObjectResponse(response).flatMap(transform)

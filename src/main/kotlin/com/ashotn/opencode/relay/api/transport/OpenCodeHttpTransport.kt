package com.ashotn.opencode.relay.api.transport

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Suppress("UNUSED_PARAMETER")
class OpenCodeHttpTransport(
    defaultConnectTimeoutMs: Int = 3_000,
    private val defaultReadTimeoutMs: Int = 5_000,
    authorizationHeaderProvider: () -> String? = { null },
) {
    private val httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(defaultConnectTimeoutMs.toLong()))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    fun get(
        uri: URI,
        authorizationHeader: String?,
    ): ApiResult<String?> = request(HttpMethod.GET, uri, authorizationHeader)

    fun post(uri: URI, authorizationHeader: String?, payload: String): ApiResult<String?> =
        request(HttpMethod.POST, uri, authorizationHeader, payload)

    fun patch(
        uri: URI,
        authorizationHeader: String?,
        payload: String,
        timeout: Duration? = null,
    ): ApiResult<String?> = request(HttpMethod.PATCH, uri, authorizationHeader, payload, timeout)

    fun delete(uri: URI, authorizationHeader: String?): ApiResult<String?> =
        request(HttpMethod.DELETE, uri, authorizationHeader)

    private fun request(
        method: HttpMethod,
        uri: URI,
        authorizationHeader: String?,
        payload: String? = null,
        timeout: Duration? = null,
    ): ApiResult<String?> {
        val request = HttpRequest.newBuilder(uri)
            .method(method.name, payload?.let { HttpRequest.BodyPublishers.ofString(it, Charsets.UTF_8) }
                ?: HttpRequest.BodyPublishers.noBody())
            .header("Accept", APPLICATION_JSON)
            .apply {
                if (payload != null) header("Content-Type", APPLICATION_JSON)
                authorizationHeader?.let { header("Authorization", it) }
                timeout(timeout ?: Duration.ofMillis(defaultReadTimeoutMs.toLong()))
            }
            .build()
        return send(request)
    }

    private fun send(request: HttpRequest): ApiResult<String?> =
        try {
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
            val statusCode = response.statusCode()
            val body = response.body().takeIf { it.isNotEmpty() }
            if (statusCode in 200..299) {
                ApiResult.Success(body)
            } else {
                ApiResult.Failure(ApiError.HttpError(statusCode, body))
            }
        } catch (e: java.net.http.HttpTimeoutException) {
            ApiResult.Failure(ApiError.NetworkError("Request timed out", e))
        } catch (e: java.io.IOException) {
            ApiResult.Failure(ApiError.NetworkError(e.message ?: "Network I/O error", e))
        }

    // shortcut: V1 signatures/auth parameter are compile-only stubs; remove as retained clients are ported.
    fun get(
        port: Int,
        path: String,
        accept: String = APPLICATION_JSON,
    ): ApiResult<String?> = V1_DISCONNECTED

    fun post(
        port: Int,
        path: String,
        payload: String,
        accept: String = APPLICATION_JSON,
    ): ApiResult<String?> = V1_DISCONNECTED

    fun patch(
        port: Int,
        path: String,
        payload: String,
        accept: String = APPLICATION_JSON,
    ): ApiResult<String?> = V1_DISCONNECTED

    fun delete(
        port: Int,
        path: String,
        accept: String = APPLICATION_JSON,
    ): ApiResult<String?> = V1_DISCONNECTED

    fun parseJsonObject(body: String?): ApiResult<JsonObject> {
        if (body.isNullOrBlank()) {
            return ApiResult.Failure(ApiError.ParseError("Response body is empty"))
        }
        return try {
            val root = JsonParser.parseString(body)
            if (!root.isJsonObject) {
                ApiResult.Failure(ApiError.ParseError("Expected JSON object"))
            } else {
                ApiResult.Success(root.asJsonObject)
            }
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.ParseError("Malformed JSON", e))
        }
    }

    fun parseJsonElement(body: String?): ApiResult<JsonElement> {
        if (body.isNullOrBlank()) {
            return ApiResult.Failure(ApiError.ParseError("Response body is empty"))
        }
        return try {
            ApiResult.Success(JsonParser.parseString(body))
        } catch (e: Exception) {
            ApiResult.Failure(ApiError.ParseError("Malformed JSON", e))
        }
    }

    companion object {
        const val APPLICATION_JSON = "application/json"
        private val V1_DISCONNECTED = ApiResult.Failure(ApiError.NetworkError("V1 API transport is disconnected"))
    }
}

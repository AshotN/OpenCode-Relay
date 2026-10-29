package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Suppress("UNUSED_PARAMETER")
class EventStreamClient(
    private val connectTimeoutMs: Int = 5_000,
    readTimeoutMs: Int = 0,
    authorizationHeaderProvider: () -> String? = { null },
) {
    class AuthenticationException(message: String) : IOException(message)

    private val httpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(connectTimeoutMs.toLong()))
            .build()
    }

    fun events(uri: URI, authorizationHeader: String?): Flow<ApiResult<String>> = flow {
        val request = HttpRequest.newBuilder(uri)
            .header("Accept", "text/event-stream")
            .apply { authorizationHeader?.let { header("Authorization", it) } }
            .build()
        val response = runInterruptible { httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream()) }
        response.body().bufferedReader(Charsets.UTF_8).use { reader ->
            if (response.statusCode() !in 200..299) {
                val body = runInterruptible { reader.readText() }
                emit(ApiResult.Failure(ApiError.HttpError(response.statusCode(), body)))
                return@flow
            }
            val contentType = response.headers().firstValue("Content-Type").orElse(null)
            if (contentType?.startsWith("text/event-stream") != true) {
                emit(ApiResult.Failure(ApiError.NetworkError("Unexpected event stream content type")))
                return@flow
            }

            // shortcut: data-only SSE framing; reconsider bundled Ktor at minimum IDE 262 (its client module is internal in 253).
            val data = mutableListOf<String>()
            while (true) {
                val line = runInterruptible { reader.readLine() } ?: break
                when {
                    line.isEmpty() && data.isNotEmpty() -> {
                        emit(ApiResult.Success(data.joinToString("\n")))
                        data.clear()
                    }

                    line.startsWith("data:") -> data.add(line.substring(5).removePrefix(" "))
                }
            }
        }
    }.catch { error ->
        if (error is IOException) emit(ApiResult.Failure(ApiError.NetworkError("Event stream disconnected", error)))
        else throw error
    }.flowOn(Dispatchers.IO)

    // shortcut: V1 signatures are compile-only stubs; remove when the retained SseClient is ported/deleted.
    fun consume(port: Int, onLine: (String) -> Unit): Unit = throw IOException("V1 SSE transport is disconnected")

    fun disconnect() = Unit
}

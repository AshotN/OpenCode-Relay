package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.service.OpenCodeConnection
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.util.getObjectOrNull
import com.ashotn.opencode.relay.util.getStringOrNull
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlin.time.Duration.Companion.milliseconds

private val logger = Logger.getInstance(OpenCodeEventClient::class.java)

internal class OpenCodeEventClient(
    private val readConnection: () -> ApiResult<OpenCodeConnection?>,
    private val transport: EventStreamClient = EventStreamClient(),
) {
    fun events(): Flow<OpenCodeEvent> = flow {
        while (currentCoroutineContext().isActive) {
            val result = runInterruptible { readConnection() }
            val connection = (result as? ApiResult.Success)?.value
            if (connection != null) {
                val endpoint = Endpoints.events()
                transport.events(connection.url.resolve(endpoint.path), connection.authorizationHeader)
                    .collect { event ->
                        if (event is ApiResult.Success) {
                            parseEvent(event.value)?.let { emit(it) }
                        }
                    }
            }
            delay(1_000.milliseconds)
        }
    }.flowOn(Dispatchers.IO)

    private fun parseEvent(json: String): OpenCodeEvent? {
        val element = try {
            JsonParser.parseString(json)
        } catch (_: JsonParseException) {
            logger.warn("Skipping native SSE event: invalid JSON")
            return null
        }
        if (!element.isJsonObject) {
            logger.warn("Skipping native SSE event: expected a JSON object")
            return null
        }

        val event = element.asJsonObject
        val type = event.getStringOrNull("type")
        val data = event.getObjectOrNull("data")
        val directory = event.getObjectOrNull("location")?.getStringOrNull("directory")

        if (type == null || data == null) {
            logger.warn("Skipping native SSE event: missing or invalid type/data")
            return null
        }

        return OpenCodeEvent(type, data, directory)
    }
}

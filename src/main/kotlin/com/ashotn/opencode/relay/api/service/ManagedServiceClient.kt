package com.ashotn.opencode.relay.api.service

import com.ashotn.opencode.relay.OpenCodeProcessEnvironment
import com.ashotn.opencode.relay.api.Endpoints
import com.ashotn.opencode.relay.api.transport.ApiError
import com.ashotn.opencode.relay.api.transport.ApiResult
import com.ashotn.opencode.relay.api.transport.OpenCodeHttpTransport
import com.ashotn.opencode.relay.api.transport.mapJsonObjectResponse
import com.ashotn.opencode.relay.api.transport.withParseContext
import com.ashotn.opencode.relay.settings.OpenCodeSettings
import com.ashotn.opencode.relay.settings.processEnvironmentVariables
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.ThreadingAssertions
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Base64

class OpenCodeConnection internal constructor(
    val url: URI,
    val pid: Long,
    val version: String,
    val directory: String,
    internal val authorizationHeader: String?,
)

class ManagedServiceClient(
    private val transport: OpenCodeHttpTransport = OpenCodeHttpTransport(),
) {
    private class Registration(
        val url: URI,
        val pid: Long,
        val version: String?,
        val password: String?,
    )

    fun readConnection(project: Project): ApiResult<OpenCodeConnection?> {
        ThreadingAssertions.assertBackgroundThread()
        if (project.isDisposed) return ApiResult.Success(null)
        val directory = checkNotNull(project.basePath) { "Project directory is unavailable" }
        // Native OpenCode writes this file; Relay reads it for the server address and auth.
        val registration = try {
            OpenCodeProcessEnvironment.serviceRegistrationFile(
                OpenCodeSettings.getInstance(project).processEnvironmentVariables(),
            )
        } catch (_: IllegalArgumentException) {
            return ApiResult.Failure(ApiError.NetworkError("Native service registration location is not configured"))
        }
        return discover(registration, directory)
    }

    fun pairBrowser(connection: OpenCodeConnection): ApiResult<URI> {
        val endpoint = Endpoints.pairBrowser()
        val response = transport.post(connection.url.resolve(endpoint.path), connection.authorizationHeader, "{}")
        return transport.mapJsonObjectResponse(response) { json ->
            try {
                val code = json.string("code") ?: error("Missing pairing code")
                require(Regex("[A-Za-z0-9_-]+").matches(code))
                ApiResult.Success(connection.url.resolve("/auth/connect/$code"))
            } catch (_: RuntimeException) {
                ApiResult.Failure(ApiError.ParseError("Invalid browser pairing response"))
            }
        }.withParseContext(endpoint)
    }

    /** Reads native service registration and verifies the API connection. */
    fun discover(registrationFile: Path, directory: String): ApiResult<OpenCodeConnection?> {
        require(Path.of(directory).isAbsolute) { "An explicit absolute project directory is required" }
        val registration = when (val result = readRegistration(registrationFile)) {
            is ApiResult.Failure -> return result
            is ApiResult.Success -> result.value ?: return ApiResult.Success(null)
        }
        val authorizationHeader = registration.password?.let {
            "Basic " + Base64.getEncoder().encodeToString("opencode:$it".toByteArray(Charsets.UTF_8))
        }
        val endpoint = Endpoints.info()
        val response = transport.get(registration.url.resolve(endpoint.path), authorizationHeader)
        return transport.mapJsonObjectResponse(response) { info ->
            try {
                val version = info.string("version") ?: error("Missing version")
                val pid = info.pid()
                require(pid == registration.pid && (registration.version == null || version == registration.version))
                ApiResult.Success(OpenCodeConnection(registration.url, pid, version, directory, authorizationHeader))
            } catch (_: RuntimeException) {
                ApiResult.Failure(ApiError.ParseError("Native service info is invalid or does not match registration"))
            }
        }.withParseContext(endpoint)
    }

    private fun readRegistration(file: Path): ApiResult<Registration?> = try {
        val json = JsonParser.parseString(Files.readString(file)).asJsonObject
        val url = URI.create(json.string("url") ?: error("Missing URL"))
        require(url.scheme in setOf("http", "https") && !url.host.isNullOrEmpty())
        require(url.port in -1..65535)
        require(url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null)
        // A wildcard bind address is not a portable client destination.
        val connectionUrl = if (url.host == "0.0.0.0") {
            URI.create(url.toString().replaceFirst("://0.0.0.0", "://127.0.0.1"))
        } else url
        val pid = json.pid()
        require(pid > 0)
        ApiResult.Success(Registration(connectionUrl, pid, json.string("version"), json.string("password")))
    } catch (_: NoSuchFileException) {
        ApiResult.Success(null)
    } catch (_: IOException) {
        ApiResult.Failure(ApiError.NetworkError("Cannot read native service registration"))
    } catch (_: RuntimeException) {
        // Parser exception messages/causes can contain the registration password.
        ApiResult.Failure(ApiError.ParseError("Invalid native service registration"))
    }

    private fun JsonObject.string(name: String): String? {
        val value = get(name) ?: return null
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun JsonObject.pid(): Long {
        val value = get("pid") ?: error("Missing PID")
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asBigDecimal.longValueExact().also { require(it >= 0) }
    }
}

package com.ashotn.opencode.relay.api.event

import com.google.gson.JsonObject
import com.intellij.openapi.util.io.FileUtil

internal data class OpenCodeEvent(
    val type: String,
    val data: JsonObject,
    val directory: String?,
) {
    fun isForDirectory(directory: String?): Boolean = FileUtil.pathsEqual(this.directory, directory)
}

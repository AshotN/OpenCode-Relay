package com.ashotn.opencode.relay.api.event

import com.ashotn.opencode.relay.util.getObjectOrNull
import com.ashotn.opencode.relay.util.getStringOrNull
import com.google.gson.JsonObject
import com.intellij.openapi.util.io.FileUtil

internal data class OpenCodeEvent(
    val type: String,
    val data: JsonObject,
    val directory: String?,
) {
    // The envelope location is the publisher's context, not the move destination.
    val movedDirectory: String?
        get() = data.getObjectOrNull("location")?.getStringOrNull("directory")?.takeIf { it.isNotBlank() }

    fun isForDirectory(directory: String?): Boolean = FileUtil.pathsEqual(this.directory, directory)
}

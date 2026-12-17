package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.intellij.openapi.diff.impl.patch.PatchLine
import com.intellij.openapi.diff.impl.patch.PatchReader
import com.intellij.openapi.diff.impl.patch.PatchSyntaxException
import com.intellij.openapi.diff.impl.patch.TextFilePatch

internal data class SessionChangeDiff(val before: String, val after: String) {
    companion object {
        fun from(change: SessionFileChange): SessionChangeDiff? {
            val patch = parseTextPatch(change.patch) ?: return null
            return reconstructDiff(patch, change.patch)
        }
    }
}

private fun parseTextPatch(text: String): TextFilePatch? {
    return try {
        val reader = PatchReader(text)
        reader.parseAllPatches()
        reader.allPatches.singleOrNull() as? TextFilePatch
    } catch (_: PatchSyntaxException) {
        null
    }
}

private fun reconstructDiff(patch: TextFilePatch, sourceText: String): SessionChangeDiff? {
    if (patch.hunks.isEmpty()) return null
    // Native supplies full-file context, so the hunks contain the complete text.
    val lines = patch.hunks.flatMap { it.lines }
    val beforeLines = lines.filter { it.type != PatchLine.Type.ADD }
    val afterLines = lines.filter { it.type != PatchLine.Type.REMOVE }
    val sourceLines = sourceText.split('\n')
    val before = reconstructText(beforeLines, sourceLines)
    val after = reconstructText(afterLines, sourceLines)
    return SessionChangeDiff(before, after)
}

private fun reconstructText(lines: List<PatchLine>, sourceLines: List<String>): String {
    val result = StringBuilder()
    for (line in lines) {
        // Read original text by the IDE's line index to preserve CRLF and mixed line endings.
        val original = sourceLines[line.patchFileLineNumber].drop(1)
        result.append(original)
        if (!line.isSuppressNewLine) result.append('\n')
    }
    return result.toString()
}

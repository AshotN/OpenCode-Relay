package com.ashotn.opencode.relay.util

/**
 * Strips [projectBase] from the start of this absolute path and returns a
 * project-relative path (no leading slash).
 *
 * If this path does not start with [projectBase], the original string is returned unchanged.
 */
fun String.toProjectRelativePath(projectBase: String): String =
    normalizeProjectPath(this).let { path ->
        val base = normalizeProjectPath(projectBase).trimEnd('/')
        val baseWithSlash = "$base/"
        when {
            samePath(path, base) -> ""
            startsWithPath(path, baseWithSlash) -> path.substring(baseWithSlash.length)
            else -> this
        }
    }

private val WINDOWS_ABSOLUTE_PATH = Regex("^[A-Za-z]:/.*")

private fun normalizeProjectPath(path: String): String = path.replace('\\', '/')

private fun isWindowsAbsolutePath(path: String): Boolean = WINDOWS_ABSOLUTE_PATH.matches(path)

private fun samePath(path: String, base: String): Boolean =
    if (isWindowsAbsolutePath(path) && isWindowsAbsolutePath(base)) path.equals(base, ignoreCase = true)
    else path == base

private fun startsWithPath(path: String, baseWithSlash: String): Boolean =
    if (isWindowsAbsolutePath(path) && isWindowsAbsolutePath(baseWithSlash)) {
        path.startsWith(baseWithSlash, ignoreCase = true)
    } else {
        path.startsWith(baseWithSlash)
    }

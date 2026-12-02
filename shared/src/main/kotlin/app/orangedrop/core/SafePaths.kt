package app.orangedrop.core

import java.io.File

class InvalidUploadPath(message: String) : Exception(message)

object SafePaths {
    const val MAX_DEPTH = 16

    /**
     * Resolves a client-supplied relative path (possibly "folder/sub/file.txt") inside [root].
     * Rejects "." and ".." segments outright, sanitizes every other segment and verifies that the
     * canonical result (symlinks resolved) is still inside [root].
     */
    fun resolve(root: File, relative: String): File {
        val parts = relative.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) throw InvalidUploadPath("empty path")
        if (parts.size > MAX_DEPTH) throw InvalidUploadPath("path too deep")
        if (parts.any { it == "." || it == ".." }) throw InvalidUploadPath("relative segments are not allowed")

        val rootCanonical = root.canonicalFile
        var target = rootCanonical
        for (part in parts) {
            target = File(target, FileNames.sanitizeSegment(part))
        }
        val canonical = target.canonicalFile
        if (!canonical.toPath().startsWith(rootCanonical.toPath()) || canonical == rootCanonical) {
            throw InvalidUploadPath("path escapes the target folder")
        }
        return target
    }
}

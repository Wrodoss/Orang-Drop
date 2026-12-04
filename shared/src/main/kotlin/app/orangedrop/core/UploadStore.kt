package app.orangedrop.core

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class UploadException(message: String) : Exception(message) {
    class InvalidName(message: String) : UploadException(message)
    class TooLarge(val limitBytes: Long) : UploadException("upload exceeds $limitBytes bytes")
    class InsufficientStorage : UploadException("not enough free space")
    class Incomplete : UploadException("body shorter than declared length")
    class Cancelled : UploadException("cancelled")
}

/** [relativePath] uses "/" and is relative to the save folder, e.g. "Trip/Day 1/a.jpg". */
data class SavedUpload(val file: File, val sizeBytes: Long, val relativePath: String)

/**
 * Streams an upload straight to disk in 256 KiB chunks (never buffering the whole file),
 * writes to a hidden temp file first and only renames it into place when complete.
 * Existing files are never overwritten: "a.txt" becomes "a (1).txt".
 */
class UploadStore(
    private val root: File,
    private val maxBytes: Long,
) {
    suspend fun save(
        relativeName: String,
        body: ByteReadChannel,
        declaredLength: Long?,
        sink: TransferSink,
    ): SavedUpload {
        if (declaredLength != null && declaredLength > maxBytes) throw UploadException.TooLarge(maxBytes)

        val target = try {
            SafePaths.resolve(root, relativeName)
        } catch (e: InvalidUploadPath) {
            throw UploadException.InvalidName(e.message ?: "invalid name")
        }
        val dir = target.parentFile ?: throw UploadException.InvalidName("invalid name")

        withContext(Dispatchers.IO) {
            try {
                Files.createDirectories(dir.toPath())
            } catch (e: IOException) {
                throw UploadException.InvalidName("cannot create folder")
            }
        }
        if (declaredLength != null && dir.usableSpace < declaredLength + MIN_FREE_BYTES) {
            throw UploadException.InsufficientStorage()
        }

        val tmp = File(dir, ".orangedrop-${Tokens.randomHex(6)}.part")
        var moved = false
        try {
            var total = 0L
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = body.readAvailable(buffer, 0, buffer.size)
                    if (n < 0) break
                    if (n == 0) continue
                    if (sink.isCancelled()) throw UploadException.Cancelled()
                    total += n
                    if (total > maxBytes) throw UploadException.TooLarge(maxBytes)
                    withContext(Dispatchers.IO) { out.write(buffer, 0, n) }
                    sink.onBytes(n.toLong())
                }
            }
            if (declaredLength != null && total != declaredLength) throw UploadException.Incomplete()
            if (sink.isCancelled()) throw UploadException.Cancelled()

            val finalFile = withContext(Dispatchers.IO) { moveUnique(tmp, dir, target.name) }
            moved = true
            val relative = root.canonicalFile.toPath().relativize(finalFile.canonicalFile.toPath())
                .toString().replace('\\', '/')
            return SavedUpload(finalFile, total, relative)
        } finally {
            if (!moved) tmp.delete()
        }
    }

    private fun moveUnique(tmp: File, dir: File, baseName: String): File {
        var counter = 0
        while (true) {
            val dest = File(dir, FileNames.withCounter(baseName, counter))
            try {
                // No REPLACE_EXISTING and no ATOMIC_MOVE: an existing file must fail, never be replaced.
                Files.move(tmp.toPath(), dest.toPath())
                return dest
            } catch (e: FileAlreadyExistsException) {
                counter++
                if (counter > MAX_NAME_ATTEMPTS) throw IOException("too many files with the same name")
            }
        }
    }

    private companion object {
        const val BUFFER_SIZE = 256 * 1024
        const val MIN_FREE_BYTES = 1L * 1024 * 1024
        const val MAX_NAME_ATTEMPTS = 10_000
    }
}

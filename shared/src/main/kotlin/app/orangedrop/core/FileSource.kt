package app.orangedrop.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Something that can be streamed to a client. Desktop uses [JavaFileSource];
 * Android implements this on top of content:// URIs. Nothing is ever loaded fully into memory.
 */
interface FileSource {
    val name: String
    val size: Long
    val mimeType: String?

    /** Path inside a shared folder ("Photos/2024/a.jpg"); null for a single file. */
    val relativePath: String? get() = null

    /** Opens a fresh stream starting at [offset] bytes. The caller closes it. */
    fun open(offset: Long = 0): InputStream

    /** Called when the file stops being shared; sources holding something open let go of it here. */
    fun release() {}
}

class JavaFileSource(
    private val file: File,
    override val name: String = file.name,
    override val mimeType: String? = null,
    override val relativePath: String? = null,
) : FileSource {
    override val size: Long get() = file.length()

    override fun open(offset: Long): InputStream {
        val input = FileInputStream(file)
        try {
            if (offset > 0) input.channel.position(offset)
        } catch (e: Exception) {
            input.close()
            throw e
        }
        return input
    }
}

/** A small in-memory item, e.g. a piece of text shared as "Tekst.txt". */
class BytesSource(
    override val name: String,
    private val bytes: ByteArray,
    override val mimeType: String? = "text/plain",
) : FileSource {
    override val size: Long get() = bytes.size.toLong()

    override fun open(offset: Long): InputStream {
        val input = ByteArrayInputStream(bytes)
        if (offset > 0) input.skip(offset)
        return input
    }
}

/** Shares a piece of text (or a link) as a small .txt file named after the current time. */
object TextShare {
    fun create(text: String): BytesSource {
        val now = java.time.LocalTime.now()
        val stamp = now.hour.toString().padStart(2, '0') + "-" + now.minute.toString().padStart(2, '0')
        return BytesSource("Tekst $stamp.txt", text.toByteArray(Charsets.UTF_8))
    }
}

object MimeTypes {
    private val byExtension = mapOf(
        "txt" to "text/plain", "html" to "text/html", "htm" to "text/html", "css" to "text/css",
        "csv" to "text/csv", "json" to "application/json", "xml" to "application/xml",
        "pdf" to "application/pdf", "zip" to "application/zip", "gz" to "application/gzip",
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar",
        "apk" to "application/vnd.android.package-archive",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "heic" to "image/heic", "svg" to "image/svg+xml",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg", "m4a" to "audio/mp4",
        "flac" to "audio/flac",
        "mp4" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "mov" to "video/quicktime", "avi" to "video/x-msvideo",
    )

    const val FALLBACK = "application/octet-stream"

    fun guess(fileName: String, declared: String? = null): String {
        if (!declared.isNullOrBlank() && declared.contains('/') && declared.length < 100 &&
            declared.none { it.isWhitespace() || it.code < 0x20 }
        ) {
            return declared
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return byExtension[ext] ?: FALLBACK
    }
}

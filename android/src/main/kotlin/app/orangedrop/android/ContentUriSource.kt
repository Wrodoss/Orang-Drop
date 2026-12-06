package app.orangedrop.android

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.orangedrop.core.FileSource
import java.io.IOException
import java.io.InputStream

/** A file chosen through the system picker. Streams from the content:// URI, never copying it to memory. */
class ContentUriSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
    override val size: Long,
    override val mimeType: String?,
    override val relativePath: String? = null,
) : FileSource {

    override fun open(offset: Long): InputStream {
        val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open $uri")
        val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        if (offset > 0) {
            try {
                input.channel.position(offset)
            } catch (e: Exception) {
                // Not seekable: fall back to skipping.
                var left = offset
                while (left > 0) {
                    val skipped = input.skip(left)
                    if (skipped <= 0) break
                    left -= skipped
                }
            }
        }
        return input
    }

    companion object {
        fun from(resolver: ContentResolver, uri: Uri): ContentUriSource? {
            var name: String? = null
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIndex = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !c.isNull(nameIndex)) name = c.getString(nameIndex)
                    val sizeIndex = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !c.isNull(sizeIndex)) size = c.getLong(sizeIndex)
                }
            }
            if (size < 0) {
                size = try {
                    resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                } catch (e: Exception) {
                    -1L
                }
            }
            if (size < 0) return null
            val finalName = name ?: uri.lastPathSegment ?: "plik"
            return ContentUriSource(resolver, uri, finalName, size, resolver.getType(uri))
        }
    }
}

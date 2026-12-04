package app.orangedrop.android

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import app.orangedrop.core.MimeTypes
import app.orangedrop.core.ReceivedFile
import java.io.IOException

/**
 * Uploads land in the app's private staging folder; this moves them into the public
 * Downloads/OrangeDrop folder (keeping sub-folders) so they show up in any file manager.
 */
object MediaStoreExport {
    const val FOLDER = "Download/OrangeDrop"

    fun export(context: Context, received: ReceivedFile) {
        val resolver = context.contentResolver
        val sub = received.relativePath.substringBeforeLast('/', "")
        val relative = if (sub.isEmpty()) FOLDER else "$FOLDER/$sub"
        val name = received.file.name

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MimeTypes.guess(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot write $uri")
            out.use { target -> received.file.inputStream().use { it.copyTo(target, 256 * 1024) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            received.file.delete()
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            // The original stays in the app folder, so nothing is lost.
        }
    }
}

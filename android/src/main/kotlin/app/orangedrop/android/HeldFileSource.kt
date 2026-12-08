package app.orangedrop.android

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.orangedrop.core.FileSource
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * A file received from Android's Share menu. Android only lets us read such a file while the
 * receiving screen lives, so the file is opened once, right away, and kept open for the whole session.
 * Several downloads can read it at the same time: every stream tracks its own position.
 */
class HeldFileSource private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val input: FileInputStream,
    override val name: String,
    override val size: Long,
    override val mimeType: String?,
) : FileSource {
    private val channel: FileChannel = input.channel

    override fun open(offset: Long): InputStream = PositionalStream(channel, offset)

    override fun release() {
        try {
            descriptor.close()
        } catch (e: IOException) {
            // already closed
        }
    }

    companion object {
        /** Opens [uri] now and keeps it open; null when the provider gives no seekable file (the caller falls back). */
        fun hold(resolver: ContentResolver, uri: Uri): HeldFileSource? {
            val meta = ContentUriSource.from(resolver, uri) ?: return null
            val descriptor = try {
                resolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
                null
            } ?: return null
            return try {
                val stream = FileInputStream(descriptor.fileDescriptor)
                // Positional reads need a seekable file; a pipe fails right here.
                stream.channel.read(ByteBuffer.allocate(1), 0)
                HeldFileSource(descriptor, stream, meta.name, meta.size, meta.mimeType)
            } catch (e: Exception) {
                try {
                    descriptor.close()
                } catch (closeError: IOException) {
                    // ignore
                }
                null
            }
        }
    }
}

/** Reads from [position] with positional reads, so streams sharing one channel never disturb each other. */
private class PositionalStream(private val channel: FileChannel, private var position: Long) : InputStream() {
    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = channel.read(ByteBuffer.wrap(b, off, len), position)
        if (n > 0) position += n
        return n
    }
}

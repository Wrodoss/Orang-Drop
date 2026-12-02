package app.orangedrop.core

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** Streams an [InputStream] to the client; the body is never held in memory. */
internal class StreamContent(
    private val stream: InputStream,
    length: Long,
    override val contentType: ContentType?,
    override val status: HttpStatusCode?,
    override val headers: Headers,
) : OutgoingContent.ReadChannelContent() {
    override val contentLength: Long? = length

    override fun readFrom(): ByteReadChannel = stream.toByteReadChannel()
}

/**
 * Reads at most [limit] bytes from [source], reports progress, honours user cancellation and
 * finalises the transfer record when the stream ends or is closed early.
 */
internal class LimitedProgressInputStream(
    private val source: InputStream,
    private val limit: Long,
    private val handle: TransferHandle,
) : InputStream() {
    private var remaining = limit
    private var closed = false
    private var completed = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (handle.isCancelled()) throw IOException("Transfer cancelled")
        if (remaining <= 0) {
            finishOnce()
            return -1
        }
        val n = source.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n < 0) throw EOFException("File ended before expected length")
        remaining -= n
        handle.onBytes(n.toLong())
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            source.close()
        } finally {
            if (remaining <= 0) finishOnce() else handle.abort()
        }
    }

    private fun finishOnce() {
        if (!completed) {
            completed = true
            handle.complete()
        }
    }
}

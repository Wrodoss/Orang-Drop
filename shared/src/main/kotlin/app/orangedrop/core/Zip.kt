package app.orangedrop.core

import java.io.IOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Streams every shared file into one zip, keeping folder structure, without temp files or big buffers. */
internal object ZipWriter {
    fun write(out: OutputStream, files: List<SharedFile>, sink: TransferSink) {
        val zip = ZipOutputStream(out)
        // Photos and videos do not compress; skipping deflate keeps the transfer fast.
        zip.setLevel(Deflater.NO_COMPRESSION)
        val used = HashSet<String>()
        val buffer = ByteArray(256 * 1024)
        for (file in files) {
            if (sink.isCancelled()) throw IOException("cancelled")
            zip.putNextEntry(ZipEntry(uniqueEntry(file.path, used)))
            file.source.open(0).use { input ->
                while (true) {
                    if (sink.isCancelled()) throw IOException("cancelled")
                    val n = input.read(buffer)
                    if (n < 0) break
                    zip.write(buffer, 0, n)
                    sink.onBytes(n.toLong())
                }
            }
            zip.closeEntry()
        }
        zip.finish()
    }

    private fun uniqueEntry(path: String, used: MutableSet<String>): String {
        if (used.add(path)) return path
        val dir = path.substringBeforeLast('/', "")
        val leaf = path.substringAfterLast('/')
        var counter = 1
        while (true) {
            val candidate = (if (dir.isEmpty()) "" else "$dir/") + FileNames.withCounter(leaf, counter)
            if (used.add(candidate)) return candidate
            counter++
        }
    }
}

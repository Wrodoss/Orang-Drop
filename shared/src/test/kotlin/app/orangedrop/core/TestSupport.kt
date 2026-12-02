package app.orangedrop.core

import java.io.File
import java.nio.file.Files

class FakeClock(var now: Long = 1_000_000L) : Clock {
    override fun nowMs(): Long = now
    fun advance(ms: Long) { now += ms }
}

class TestSink(var cancelled: Boolean = false) : TransferSink {
    var bytes = 0L
    override fun onBytes(n: Long) { bytes += n }
    override fun isCancelled(): Boolean = cancelled
}

fun newTempDir(prefix: String = "orangedrop-test"): File =
    Files.createTempDirectory(prefix).toFile()

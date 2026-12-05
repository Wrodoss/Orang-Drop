package app.orangedrop.core

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Seen from the device running the code: DOWNLOAD = bytes leave this device, UPLOAD = bytes arrive on it. */
enum class TransferDirection { DOWNLOAD, UPLOAD }

enum class TransferStatus { ACTIVE, DONE, FAILED, CANCELLED }

data class TransferInfo(
    val id: String,
    val name: String,
    val direction: TransferDirection,
    val totalBytes: Long?,
    val doneBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long?,
    val status: TransferStatus,
    val startedAtMs: Long,
    val finishedAtMs: Long?,
    val message: String?,
)

/** What streaming code reports to. Implemented by [TransferHandle]; tests use a fake. */
interface TransferSink {
    fun onBytes(n: Long)
    fun isCancelled(): Boolean
}

class TransferHandle internal constructor(
    val id: String,
    private val tracker: TransferTracker,
    private val cancelFlag: AtomicBoolean,
) : TransferSink {
    override fun onBytes(n: Long) {
        tracker.recordBytes(id, n)
    }

    override fun isCancelled(): Boolean = cancelFlag.get()

    fun complete() {
        tracker.finish(id, TransferStatus.DONE, null)
    }

    fun fail(message: String) {
        tracker.finish(id, TransferStatus.FAILED, message)
    }

    /** Connection dropped or user cancelled: records CANCELLED if the user asked for it, FAILED otherwise. */
    fun abort() {
        if (cancelFlag.get()) {
            tracker.finish(id, TransferStatus.CANCELLED, null)
        } else {
            tracker.finish(id, TransferStatus.FAILED, "interrupted")
        }
    }
}

/** Live progress (speed, ETA) and a bounded in-memory history. Nothing is written to disk or logs. */
class TransferTracker(
    private val clock: Clock = Clock.SYSTEM,
    private val historyLimit: Int = 100,
) {
    private class Entry(
        val id: String,
        val name: String,
        val direction: TransferDirection,
        val total: Long?,
        val startedAt: Long,
        val cancelFlag: AtomicBoolean,
    ) {
        var done = 0L
        var speed = 0L
        var lastSampleAt = startedAt
        var lastSampleBytes = 0L
        var lastActivityAt = startedAt
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val activeState = MutableStateFlow<List<TransferInfo>>(emptyList())
    private val historyState = MutableStateFlow<List<TransferInfo>>(emptyList())

    val active: StateFlow<List<TransferInfo>> = activeState.asStateFlow()

    /** Finished transfers, newest first. */
    val history: StateFlow<List<TransferInfo>> = historyState.asStateFlow()

    fun start(name: String, direction: TransferDirection, totalBytes: Long?): TransferHandle {
        val now = clock.nowMs()
        val entry = Entry(Tokens.randomHex(6), name, direction, totalBytes, now, AtomicBoolean(false))
        synchronized(lock) {
            entries[entry.id] = entry
            publishActive()
        }
        return TransferHandle(entry.id, this, entry.cancelFlag)
    }

    /** Asks a running transfer to stop. Returns false if the id is unknown. */
    fun cancel(id: String): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return false
        entry.cancelFlag.set(true)
        true
    }

    fun cancelAll() {
        synchronized(lock) { entries.values.forEach { it.cancelFlag.set(true) } }
    }

    /** Marks transfers that made no progress for [idleMs] as failed (e.g. client vanished). */
    fun reapStale(idleMs: Long) {
        val now = clock.nowMs()
        val stale = synchronized(lock) {
            entries.values.filter { now - it.lastActivityAt > idleMs }.map { it.id }
        }
        stale.forEach { finish(it, TransferStatus.FAILED, "stalled") }
    }

    fun clearHistory() {
        historyState.value = emptyList()
    }

    internal fun recordBytes(id: String, n: Long) {
        if (n <= 0) return
        synchronized(lock) {
            val e = entries[id] ?: return
            val now = clock.nowMs()
            e.done += n
            e.lastActivityAt = now
            val dt = now - e.lastSampleAt
            if (dt >= SAMPLE_INTERVAL_MS) {
                val instant = (e.done - e.lastSampleBytes) * 1000 / dt
                e.speed = if (e.speed == 0L) instant else (e.speed * 6 + instant * 4) / 10
                e.lastSampleAt = now
                e.lastSampleBytes = e.done
                publishActive()
            }
        }
    }

    internal fun finish(id: String, status: TransferStatus, message: String?) {
        synchronized(lock) {
            val e = entries.remove(id) ?: return
            val now = clock.nowMs()
            val elapsed = maxOf(1L, now - e.startedAt)
            val info = snapshot(e, status, now, message, finalSpeed = e.done * 1000 / elapsed)
            publishActive()
            if (e.done > 0 || status == TransferStatus.DONE) {
                historyState.value = (listOf(info) + historyState.value).take(historyLimit)
            }
        }
    }

    private fun publishActive() {
        activeState.value = entries.values.map { snapshot(it, TransferStatus.ACTIVE, null, null, it.speed) }
    }

    private fun snapshot(
        e: Entry,
        status: TransferStatus,
        finishedAt: Long?,
        message: String?,
        finalSpeed: Long,
    ): TransferInfo {
        val eta = if (status == TransferStatus.ACTIVE && e.total != null && finalSpeed > 0) {
            maxOf(0L, e.total - e.done) / finalSpeed
        } else {
            null
        }
        return TransferInfo(
            id = e.id,
            name = e.name,
            direction = e.direction,
            totalBytes = e.total,
            doneBytes = e.done,
            speedBytesPerSec = finalSpeed,
            etaSeconds = eta,
            status = status,
            startedAtMs = e.startedAt,
            finishedAtMs = finishedAt,
            message = message,
        )
    }

    private companion object {
        const val SAMPLE_INTERVAL_MS = 500L
    }
}

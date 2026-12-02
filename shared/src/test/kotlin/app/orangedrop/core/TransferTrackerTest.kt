package app.orangedrop.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransferTrackerTest {
    private val clock = FakeClock(0)
    private val tracker = TransferTracker(clock, historyLimit = 3)

    @Test fun computesSpeedAndEta() {
        val h = tracker.start("a.bin", TransferDirection.DOWNLOAD, 10_000)
        clock.now = 1_000
        h.onBytes(1_000)
        val first = tracker.active.value.single()
        assertEquals(1_000, first.speedBytesPerSec)
        assertEquals(9L, first.etaSeconds)

        clock.now = 2_000
        h.onBytes(3_000)
        val second = tracker.active.value.single()
        assertEquals(1_800, second.speedBytesPerSec) // 0.6 * 1000 + 0.4 * 3000
        assertEquals(4_000, second.doneBytes)
        assertEquals(3L, second.etaSeconds) // 6000 / 1800
    }

    @Test fun updatesAreThrottledToSampleInterval() {
        val h = tracker.start("a.bin", TransferDirection.UPLOAD, 1_000)
        clock.now = 100
        h.onBytes(100)
        assertEquals(0, tracker.active.value.single().speedBytesPerSec)
    }

    @Test fun unknownTotalHasNoEta() {
        val h = tracker.start("a.bin", TransferDirection.UPLOAD, null)
        clock.now = 1_000
        h.onBytes(500)
        assertNull(tracker.active.value.single().etaSeconds)
    }

    @Test fun completedTransferMovesToHistory() {
        val h = tracker.start("a.bin", TransferDirection.DOWNLOAD, 100)
        clock.now = 1_000
        h.onBytes(100)
        h.complete()
        assertTrue(tracker.active.value.isEmpty())
        val done = tracker.history.value.single()
        assertEquals(TransferStatus.DONE, done.status)
        assertEquals(100, done.doneBytes)
        assertEquals(100, done.speedBytesPerSec)
        h.complete() // idempotent
        assertEquals(1, tracker.history.value.size)
    }

    @Test fun cancelFlagIsVisibleAndRecordedAsCancelled() {
        val h = tracker.start("a.bin", TransferDirection.UPLOAD, 100)
        assertFalse(h.isCancelled())
        assertTrue(tracker.cancel(h.id))
        assertTrue(h.isCancelled())
        h.onBytes(10)
        h.abort()
        assertEquals(TransferStatus.CANCELLED, tracker.history.value.single().status)
        assertFalse(tracker.cancel("unknown"))
    }

    @Test fun abortWithoutCancelIsFailure() {
        val h = tracker.start("a.bin", TransferDirection.DOWNLOAD, 100)
        h.onBytes(10)
        h.abort()
        assertEquals(TransferStatus.FAILED, tracker.history.value.single().status)
    }

    @Test fun zeroByteFailuresAreNotRecorded() {
        val h = tracker.start("probe.bin", TransferDirection.DOWNLOAD, 100)
        h.abort()
        assertTrue(tracker.history.value.isEmpty())
    }

    @Test fun historyIsBoundedNewestFirst() {
        for (i in 1..5) tracker.start("f$i", TransferDirection.DOWNLOAD, 1).complete()
        assertEquals(listOf("f5", "f4", "f3"), tracker.history.value.map { it.name })
    }

    @Test fun staleTransfersAreReaped() {
        val h = tracker.start("a.bin", TransferDirection.DOWNLOAD, 100)
        clock.now = 30_000
        h.onBytes(10)
        clock.now = 100_000
        tracker.reapStale(idleMs = 60_000)
        assertTrue(tracker.active.value.isEmpty())
        assertEquals(TransferStatus.FAILED, tracker.history.value.single().status)
    }

    @Test fun cancelAllFlagsEverything() {
        val a = tracker.start("a", TransferDirection.DOWNLOAD, 1)
        val b = tracker.start("b", TransferDirection.UPLOAD, 1)
        tracker.cancelAll()
        assertTrue(a.isCancelled() && b.isCancelled())
    }
}

package app.orangedrop.core

import io.ktor.utils.io.ByteReadChannel
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class UploadStoreTest {
    private val root = newTempDir()
    private val store = UploadStore(root, maxBytes = 1_000)

    @AfterTest fun cleanup() { root.deleteRecursively() }

    private fun save(name: String, data: ByteArray, declared: Long? = data.size.toLong(), sink: TestSink = TestSink()) =
        runBlocking { store.save(name, ByteReadChannel(data), declared, sink) }

    private fun leftovers(dir: File = root): List<String> =
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.map { it.name }.toList()

    @Test fun savesFileAndReportsProgress() {
        val data = ByteArray(700) { it.toByte() }
        val sink = TestSink()
        val saved = save("a.bin", data, sink = sink)
        assertContentEquals(data, saved.file.readBytes())
        assertEquals(700, saved.sizeBytes)
        assertEquals(700, sink.bytes)
        assertTrue(leftovers().isEmpty())
    }

    @Test fun neverOverwritesExistingFiles() {
        val first = save("a.txt", "one".toByteArray())
        val second = save("a.txt", "two".toByteArray())
        assertEquals("a.txt", first.file.name)
        assertEquals("a (1).txt", second.file.name)
        assertEquals("one", first.file.readText())
        assertEquals("two", second.file.readText())
    }

    @Test fun keepsFolderStructure() {
        val saved = save("Trip/Day 1/a.txt", "x".toByteArray())
        assertEquals(File(root.canonicalFile, "Trip/Day 1/a.txt"), saved.file)
    }

    @Test fun reservedNamesAreRenamed() {
        assertEquals("_CON.txt", save("CON.txt", "x".toByteArray()).file.name)
    }

    @Test fun rejectsTraversalAndWritesNothingOutside() {
        assertFailsWith<UploadException.InvalidName> { save("../../evil.txt", "x".toByteArray()) }
        assertTrue(File(root.canonicalFile.parentFile, "evil.txt").exists().not())
    }

    @Test fun declaredLengthOverLimitFailsEarly() {
        assertFailsWith<UploadException.TooLarge> { save("big.bin", ByteArray(10), declared = 5_000) }
        assertTrue(leftovers().isEmpty())
    }

    @Test fun streamingPastLimitFailsAndCleansUp() {
        assertFailsWith<UploadException.TooLarge> { save("big.bin", ByteArray(2_000), declared = null) }
        assertTrue(leftovers().isEmpty())
        assertTrue(root.listFiles().orEmpty().none { it.name == "big.bin" })
    }

    @Test fun shortBodyIsIncompleteAndCleansUp() {
        assertFailsWith<UploadException.Incomplete> { save("a.bin", ByteArray(5), declared = 10) }
        assertTrue(leftovers().isEmpty())
    }

    @Test fun cancellationStopsAndCleansUp() {
        assertFailsWith<UploadException.Cancelled> {
            save("a.bin", ByteArray(500), sink = TestSink(cancelled = true))
        }
        assertTrue(leftovers().isEmpty())
        assertTrue(root.listFiles().orEmpty().none { it.name == "a.bin" })
    }

    @Test fun fileInTheWayOfAFolderIsRejected() {
        save("data", "x".toByteArray())
        assertFailsWith<UploadException.InvalidName> { save("data/inner.txt", "y".toByteArray()) }
    }
}

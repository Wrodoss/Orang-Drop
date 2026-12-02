package app.orangedrop.core

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SafePathsTest {
    private val root = newTempDir()

    @AfterTest fun cleanup() { root.deleteRecursively() }

    @Test fun plainNameResolvesInsideRoot() {
        val f = SafePaths.resolve(root, "photo.jpg")
        assertEquals(File(root.canonicalFile, "photo.jpg"), f)
    }

    @Test fun nestedFolders() {
        val f = SafePaths.resolve(root, "Trip/Day 1/a.jpg")
        assertEquals(File(root.canonicalFile, "Trip/Day 1/a.jpg"), f)
    }

    @Test fun backslashesAreSeparators() {
        val f = SafePaths.resolve(root, "Trip\\a.jpg")
        assertEquals(File(root.canonicalFile, "Trip/a.jpg"), f)
    }

    @Test fun traversalIsRejected() {
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "../evil.txt") }
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "a/../../evil.txt") }
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "..\\evil.txt") }
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "./a.txt") }
    }

    @Test fun absolutePathsAreTreatedAsRelative() {
        val f = SafePaths.resolve(root, "/etc/passwd")
        assertEquals(File(root.canonicalFile, "etc/passwd"), f)
    }

    @Test fun driveLettersAreSanitized() {
        val f = SafePaths.resolve(root, "C:\\Windows\\x.txt")
        assertEquals(File(root.canonicalFile, "C_/Windows/x.txt"), f)
    }

    @Test fun emptyAndTooDeepAreRejected() {
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "") }
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "///") }
        val deep = (1..SafePaths.MAX_DEPTH + 1).joinToString("/") { "d$it" } + "/f.txt"
        assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, deep) }
    }

    @Test fun symlinkEscapeIsRejected() {
        val outside = newTempDir("orangedrop-outside")
        try {
            try {
                Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
            } catch (e: Exception) {
                return // file system without symlink support: nothing to verify here
            }
            assertFailsWith<InvalidUploadPath> { SafePaths.resolve(root, "link/evil.txt") }
            assertTrue(outside.listFiles().orEmpty().isEmpty())
        } finally {
            outside.deleteRecursively()
        }
    }
}

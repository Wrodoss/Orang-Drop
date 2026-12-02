package app.orangedrop.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileNamesTest {
    @Test fun replacesIllegalCharacters() {
        assertEquals("a_b_c_d.txt", FileNames.sanitizeSegment("a:b*c?d.txt"))
        assertEquals("_.._x", FileNames.sanitizeSegment("/.._x"))
        assertFalse(FileNames.sanitizeSegment("x/y\\z").contains('/'))
        assertFalse(FileNames.sanitizeSegment("x/y\\z").contains('\\'))
    }

    @Test fun controlCharactersAreRemoved() {
        val out = FileNames.sanitizeSegment("a\u0000b\nc\r.txt")
        assertTrue(out.none { it.code < 0x20 })
    }

    @Test fun trailingDotsAndSpacesAreTrimmed() {
        assertEquals("report", FileNames.sanitizeSegment("report. . "))
        assertEquals("file", FileNames.sanitizeSegment("..."))
        assertEquals("file", FileNames.sanitizeSegment("   "))
    }

    @Test fun windowsReservedNamesArePrefixed() {
        assertEquals("_CON.txt", FileNames.sanitizeSegment("CON.txt"))
        assertEquals("_nul", FileNames.sanitizeSegment("nul"))
        assertEquals("_COM3.log", FileNames.sanitizeSegment("COM3.log"))
        assertEquals("CONSOLE.txt", FileNames.sanitizeSegment("CONSOLE.txt"))
    }

    @Test fun longNamesKeepExtensionAndFitByteLimit() {
        val name = "ą".repeat(300) + ".pdf"
        val out = FileNames.sanitizeSegment(name)
        assertTrue(out.endsWith(".pdf"))
        assertTrue(FileNames.utf8Length(out) <= FileNames.MAX_SEGMENT_BYTES)
    }

    @Test fun counterSuffix() {
        assertEquals("a.txt", FileNames.withCounter("a.txt", 0))
        assertEquals("a (2).txt", FileNames.withCounter("a.txt", 2))
        assertEquals("README (1)", FileNames.withCounter("README", 1))
        assertEquals(".bashrc (1)", FileNames.withCounter(".bashrc", 1))
    }

    @Test fun contentDispositionCannotInjectHeaders() {
        val header = FileNames.attachment("evil\r\nSet-Cookie: x=1\"; \\.txt")
        assertFalse(header.contains('\r'))
        assertFalse(header.contains('\n'))
        assertTrue(header.startsWith("attachment; filename=\""))
    }

    @Test fun contentDispositionKeepsUnicodeViaRfc5987() {
        val header = FileNames.attachment("zażółć.txt")
        assertTrue(header.contains("filename*=UTF-8''za%C5%BC%C3%B3%C5%82%C4%87.txt"), header)
    }
}

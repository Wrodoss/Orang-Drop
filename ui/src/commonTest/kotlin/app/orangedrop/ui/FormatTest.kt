package app.orangedrop.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class FormatTest {
    @Test fun bytes() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("1,0 KB", formatBytes(1024))
        assertEquals("1,5 KB", formatBytes(1536))
        assertEquals("5,0 MB", formatBytes(5L * 1024 * 1024))
        assertEquals("150 MB", formatBytes(150L * 1024 * 1024))
        assertEquals("—", formatBytes(-1))
    }

    @Test fun speedAndEta() {
        assertEquals("2,0 KB/s", formatSpeed(2048))
        assertEquals("—", formatSpeed(0))
        assertEquals("42 s", formatEta(42))
        assertEquals("2 min 05 s", formatEta(125))
        assertEquals("1 h 02 min", formatEta(3725))
        assertEquals("—", formatEta(null))
    }

    @Test fun pinAndBadge() {
        assertEquals("123 456", formatPin("123456"))
        assertEquals("JPG", extensionBadge("photo.jpg"))
        assertEquals("PLIK", extensionBadge("README"))
        assertEquals("PLIK", extensionBadge(".bashrc"))
        assertEquals("PLIK", extensionBadge("x.verylong"))
    }
}

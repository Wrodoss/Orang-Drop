package app.orangedrop.core

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivateNetworkTest {
    @Test fun allowsPrivateAndLocalAddresses() {
        for (ip in listOf("10.1.2.3", "172.16.0.5", "172.31.255.1", "192.168.1.23", "127.0.0.1", "169.254.3.4", "localhost", "::1", "fe80::1%wlan0", "fd12:3456::1", "::ffff:192.168.1.5")) {
            assertTrue(PrivateNetwork.isAllowedClient(ip), ip)
        }
    }

    @Test fun rejectsPublicAndMalformedAddresses() {
        for (ip in listOf("8.8.8.8", "172.32.0.1", "172.15.0.1", "192.169.0.1", "1.1.1.1", "300.1.1.1", "example.com", "", "2001:4860:4860::8888")) {
            assertFalse(PrivateNetwork.isAllowedClient(ip), ip)
        }
    }

    @Test fun lanBindingExcludesLoopbackAndLinkLocal() {
        assertTrue(LanNetwork.isPrivateLanV4(192, 168))
        assertTrue(LanNetwork.isPrivateLanV4(10, 0))
        assertTrue(LanNetwork.isPrivateLanV4(172, 20))
        assertFalse(LanNetwork.isPrivateLanV4(127, 0))
        assertFalse(LanNetwork.isPrivateLanV4(169, 254))
        assertFalse(LanNetwork.isPrivateLanV4(100, 64))
    }

    @Test fun wifiRanksBeforeEthernetBeforeUnknown() {
        assertTrue(LanNetwork.rank("wlan0", null) < LanNetwork.rank("eth0", null))
        assertTrue(LanNetwork.rank("eth0", null) < LanNetwork.rank("foo0", null))
        assertEquals(0, LanNetwork.rank("en0", "Wi-Fi"))
    }
}

class DeviceLabelTest {
    @Test fun recognisesCommonBrowsers() {
        assertEquals(
            "Chrome (Windows)",
            DeviceLabel.fromUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"),
        )
        assertEquals(
            "Edge (Windows)",
            DeviceLabel.fromUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36 Edg/126.0.0.0"),
        )
        assertEquals(
            "Safari (iOS)",
            DeviceLabel.fromUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1"),
        )
        assertEquals(
            "Firefox (Linux)",
            DeviceLabel.fromUserAgent("Mozilla/5.0 (X11; Linux x86_64; rv:127.0) Gecko/20100101 Firefox/127.0"),
        )
    }

    @Test fun unknownAgentsGetAGenericLabel() {
        assertEquals("Browser", DeviceLabel.fromUserAgent(null))
        assertEquals("Browser", DeviceLabel.fromUserAgent("curl/8.0"))
    }
}

class MimeAndRegistryTest {
    private val tmp = newTempDir()

    @AfterTest fun cleanup() { tmp.deleteRecursively() }

    @Test fun mimeGuessing() {
        assertEquals("image/jpeg", MimeTypes.guess("IMG_1.JPG"))
        assertEquals("application/pdf", MimeTypes.guess("a.pdf"))
        assertEquals(MimeTypes.FALLBACK, MimeTypes.guess("noext"))
        assertEquals("text/plain", MimeTypes.guess("x.bin", "text/plain"))
        assertEquals(MimeTypes.FALLBACK, MimeTypes.guess("x.bin", "bad\r\nvalue"))
    }

    @Test fun registryAddRemoveAndRevision() {
        val reg = ShareRegistry()
        val f1 = File(tmp, "a.txt").apply { writeText("hello") }
        val added = reg.add(JavaFileSource(f1))
        assertEquals(5, added.size)
        assertEquals(16, added.id.length)
        assertEquals("text/plain", added.mimeType)
        assertEquals(added, reg.get(added.id))
        val rev = reg.revision
        assertTrue(rev > 0)
        assertTrue(reg.remove(added.id))
        assertFalse(reg.remove(added.id))
        assertNull(reg.get(added.id))
        assertTrue(reg.revision > rev)
        assertTrue(reg.files.value.isEmpty())
    }

    @Test fun javaFileSourceSeeksToOffset() {
        val f = File(tmp, "n.bin").apply { writeBytes(ByteArray(100) { it.toByte() }) }
        val bytes = JavaFileSource(f).open(90).use { it.readBytes() }
        assertContentEquals(ByteArray(10) { (90 + it).toByte() }, bytes)
    }

    @Test fun configValidation() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { ServerConfig(allowDownload = false, allowUpload = false) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { ServerConfig(allowUpload = true, saveDir = null) }
        kotlin.test.assertFailsWith<IllegalArgumentException> { ServerConfig(port = 70000) }
    }
}

package app.orangedrop.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

data class LanAddress(val ip: String, val interfaceName: String)

/** Platform hook so the server can be tested without real network interfaces. */
interface LanProbe {
    fun bestAddress(): String?
    fun isPresent(ip: String): Boolean
}

object SystemLanProbe : LanProbe {
    override fun bestAddress(): String? = LanNetwork.best()?.ip
    override fun isPresent(ip: String): Boolean = LanNetwork.isAddressPresent(ip)
}

object LanNetwork {
    private val VIRTUAL_NAME = Regex(
        "docker|veth|virbr|vmnet|vboxnet|vethernet|hyper-v|wsl|tailscale|zerotier|utun|\\btun\\d|\\btap\\d|bluetooth|vpn|loopback",
        RegexOption.IGNORE_CASE,
    )

    /** Private IPv4 addresses on usable interfaces, best (Wi-Fi / hotspot, then Ethernet) first. */
    fun candidates(): List<LanAddress> {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: SocketException) {
            emptyList()
        }
        val found = mutableListOf<Pair<Int, LanAddress>>()
        for (nic in interfaces) {
            try {
                if (!nic.isUp || nic.isLoopback || nic.isPointToPoint) continue
            } catch (e: SocketException) {
                continue
            }
            val label = nic.name + " " + (nic.displayName ?: "")
            if (VIRTUAL_NAME.containsMatchIn(label)) continue
            for (addr in nic.inetAddresses.toList()) {
                if (addr is Inet4Address) {
                    val b = addr.address
                    if (isPrivateLanV4(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF)) {
                        found += rank(nic.name, nic.displayName) to LanAddress(addr.hostAddress ?: continue, nic.name)
                    }
                }
            }
        }
        return found.sortedWith(compareBy({ it.first }, { it.second.ip })).map { it.second }
    }

    fun best(): LanAddress? = candidates().firstOrNull()

    /** Broadcast addresses of the usable private networks, plus the limited broadcast address. */
    fun broadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: SocketException) {
            emptyList()
        }
        for (nic in interfaces) {
            try {
                if (!nic.isUp || nic.isLoopback) continue
            } catch (e: SocketException) {
                continue
            }
            for (ia in nic.interfaceAddresses) {
                val address = ia.address
                val broadcast = ia.broadcast ?: continue
                if (address is Inet4Address) {
                    val b = address.address
                    if (isPrivateLanV4(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF)) result += broadcast
                }
            }
        }
        try {
            result += InetAddress.getByName("255.255.255.255")
        } catch (e: Exception) {
            // ignore
        }
        return result.toList()
    }

    /** True while some up interface still owns [ip] (detects Wi-Fi loss / hotspot shutdown). */
    fun isAddressPresent(ip: String): Boolean {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: SocketException) {
            return false
        }
        return interfaces.any { nic ->
            val up = try { nic.isUp } catch (e: SocketException) { false }
            up && nic.inetAddresses.toList().any { it.hostAddress == ip }
        }
    }

    internal fun isPrivateLanV4(a: Int, b: Int): Boolean =
        a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)

    internal fun rank(name: String, displayName: String?): Int {
        val n = (name + " " + (displayName ?: "")).lowercase()
        return when {
            Regex("wlan|wi-?fi|wireless|\\bap\\d|swlan|\\ben0\\b").containsMatchIn(n) -> 0
            Regex("eth|ethernet|\\ben\\d").containsMatchIn(n) -> 1
            else -> 2
        }
    }
}

/** Defence in depth: even though the server binds to a private address, refuse non-local clients. */
object PrivateNetwork {
    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun isAllowedClient(remote: String): Boolean {
        val addr = remote.trim().substringBefore('%')
        if (addr.equals("localhost", ignoreCase = true)) return true
        val match = IPV4.matchEntire(addr)
        if (match != null) {
            val octets = match.groupValues.drop(1).map { it.toInt() }
            if (octets.any { it > 255 }) return false
            return isPrivateOrLocalV4(octets[0], octets[1])
        }
        if (!addr.contains(':')) return false // never resolve host names
        return try {
            when (val ip = InetAddress.getByName(addr)) {
                is Inet4Address -> {
                    val b = ip.address
                    isPrivateOrLocalV4(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF)
                }
                is Inet6Address ->
                    ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress ||
                        (ip.address[0].toInt() and 0xFE) == 0xFC
                else -> false
            }
        } catch (e: Exception) {
            false
        }
    }

    internal fun isPrivateOrLocalV4(a: Int, b: Int): Boolean =
        a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
}

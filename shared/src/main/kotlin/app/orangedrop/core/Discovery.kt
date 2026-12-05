package app.orangedrop.core

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A device on the local network that is currently sharing files. */
data class DiscoveredDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val lastSeenMs: Long,
)

/**
 * Tiny UDP broadcast protocol: a sharing device announces itself every couple of seconds,
 * devices that want to receive listen and show the list. The announcement carries no secrets;
 * connecting still needs the code or the host's tap on "Allow".
 */
object DiscoveryProtocol {
    const val PORT = 47831
    private const val MAGIC = "ORANGEDROP/1"
    private val ID = Regex("^[A-Za-z0-9_-]{8,40}$")

    data class Announcement(val id: String, val name: String, val port: Int, val sharing: Boolean)

    fun encode(id: String, name: String, port: Int, sharing: Boolean): ByteArray =
        listOf(MAGIC, id, clean(name), port.toString(), if (sharing) "send" else "receive")
            .joinToString("\n")
            .toByteArray(Charsets.UTF_8)

    fun decode(data: ByteArray, length: Int): Announcement? {
        if (length <= 0 || length > 512 || length > data.size) return null
        val lines = String(data, 0, length, Charsets.UTF_8).split('\n')
        if (lines.size != 5 || lines[0] != MAGIC) return null
        val id = lines[1]
        if (!ID.matches(id)) return null
        val name = clean(lines[2])
        if (name.isEmpty()) return null
        val port = lines[3].toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val sharing = when (lines[4]) {
            "send" -> true
            "receive" -> false
            else -> return null
        }
        return Announcement(id, name, port, sharing)
    }

    internal fun clean(name: String): String = name.filter { !it.isISOControl() }.trim().take(40)
}

/** Announces this device while it shares. */
class DiscoveryAnnouncer(private val scope: CoroutineScope) {
    val instanceId: String = Tokens.randomUrlSafe(9)

    private var job: Job? = null

    @Synchronized
    fun start(name: String, port: Int, sharing: Boolean) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) { loop(name, port, sharing) }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun loop(name: String, port: Int, sharing: Boolean) {
        val payload = DiscoveryProtocol.encode(instanceId, name, port, sharing)
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                while (currentCoroutineContext().isActive) {
                    for (target in LanNetwork.broadcastAddresses()) {
                        try {
                            socket.send(DatagramPacket(payload, payload.size, target, DiscoveryProtocol.PORT))
                        } catch (e: IOException) {
                            // This interface cannot broadcast right now; try the others.
                        }
                    }
                    delay(ANNOUNCE_INTERVAL_MS)
                }
            }
        } catch (e: IOException) {
            // No usable network: nothing to announce on.
        }
    }

    private companion object {
        const val ANNOUNCE_INTERVAL_MS = 2_000L
    }
}

/** Collects announcements from other devices. Start it only while the "receive" screen is open. */
class DiscoveryListener(
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.SYSTEM,
    private val ownId: () -> String? = { null },
) {
    private val devices = LinkedHashMap<String, DiscoveredDevice>()
    private val state = MutableStateFlow<List<DiscoveredDevice>>(emptyList())

    /** Devices seen in the last few seconds, sorted by name. */
    val found: StateFlow<List<DiscoveredDevice>> = state.asStateFlow()

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { listen() }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        synchronized(devices) { devices.clear() }
        state.value = emptyList()
    }

    internal fun handle(data: ByteArray, length: Int, sourceIp: String) {
        val a = DiscoveryProtocol.decode(data, length) ?: return
        if (!a.sharing || a.id == ownId()) return
        if (!PrivateNetwork.isAllowedClient(sourceIp)) return
        val now = clock.nowMs()
        synchronized(devices) {
            devices[a.id] = DiscoveredDevice(a.id, a.name, sourceIp, a.port, now)
            publishLocked(now)
        }
    }

    internal fun expire() {
        synchronized(devices) { publishLocked(clock.nowMs()) }
    }

    private fun publishLocked(now: Long) {
        devices.entries.removeAll { now - it.value.lastSeenMs > TTL_MS }
        val next = devices.values.sortedBy { it.name.lowercase() }
        if (next != state.value) state.value = next
    }

    private suspend fun listen() {
        while (currentCoroutineContext().isActive) {
            try {
                DatagramSocket(null as SocketAddress?).use { socket ->
                    socket.reuseAddress = true
                    socket.broadcast = true
                    socket.soTimeout = 1_000
                    socket.bind(InetSocketAddress(DiscoveryProtocol.PORT))
                    val buffer = ByteArray(1024)
                    val packet = DatagramPacket(buffer, buffer.size)
                    while (currentCoroutineContext().isActive) {
                        try {
                            packet.length = buffer.size
                            socket.receive(packet)
                            handle(packet.data, packet.length, packet.address?.hostAddress.orEmpty())
                        } catch (e: SocketTimeoutException) {
                            // nothing arrived this second
                        }
                        expire()
                    }
                }
            } catch (e: IOException) {
                delay(RETRY_MS)
            }
        }
    }

    private companion object {
        const val TTL_MS = 7_000L
        const val RETRY_MS = 5_000L
    }
}

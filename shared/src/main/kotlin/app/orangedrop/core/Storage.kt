package app.orangedrop.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Small persistent key-value storage (history, trusted devices). Failures never crash the app. */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

class MemoryStore : KeyValueStore {
    private val map = ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
    override fun remove(key: String) {
        map.remove(key)
    }
}

/** One small file per key inside [dir]; writes go through a temp file so a crash cannot leave half a file. */
class FileKeyValueStore(private val dir: File) : KeyValueStore {
    private val keyPattern = Regex("^[a-z0-9_]{1,40}$")

    private fun fileFor(key: String): File {
        require(keyPattern.matches(key)) { "Invalid key" }
        return File(dir, "$key.json")
    }

    override fun get(key: String): String? = try {
        fileFor(key).takeIf { it.isFile }?.readText(Charsets.UTF_8)
    } catch (e: IOException) {
        null
    }

    override fun put(key: String, value: String) {
        val target = fileFor(key) // validates the key before anything is written
        try {
            dir.mkdirs()
            val tmp = File(dir, "$key.tmp")
            tmp.writeText(value, Charsets.UTF_8)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            // Storage is best-effort.
        }
    }

    override fun remove(key: String) {
        try {
            fileFor(key).delete()
        } catch (e: IOException) {
            // ignore
        }
    }
}

/** A stable random id for this installation, used so other devices can recognise it. */
class DeviceIdentity(store: KeyValueStore) {
    val id: String

    init {
        val saved = store.get(KEY)?.trim()
        id = if (saved != null && PATTERN.matches(saved)) {
            saved
        } else {
            Tokens.randomUrlSafe(12).also { store.put(KEY, it) }
        }
    }

    private companion object {
        const val KEY = "device_id"
        val PATTERN = Regex("^[A-Za-z0-9_-]{8,40}$")
    }
}

@Serializable
data class TrustedDevice(val id: String, val name: String, val tokenHash: String, val addedAtMs: Long)

/**
 * Devices the host chose to remember. The host keeps only a hash of each device's long random token;
 * a device presenting its token is let in without a prompt. Forgetting a device revokes it.
 */
class TrustedDevices(private val store: KeyValueStore, private val clock: Clock = Clock.SYSTEM) {
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(load())

    val devices: StateFlow<List<TrustedDevice>> = state.asStateFlow()

    private fun load(): List<TrustedDevice> = try {
        store.get(KEY)?.let { json.decodeFromString<List<TrustedDevice>>(it) } ?: emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    /** Remembers a device and returns its secret token (shown to that device once). */
    @Synchronized
    fun add(name: String): String {
        val token = Tokens.randomUrlSafe(32)
        val device = TrustedDevice(Tokens.randomHex(6), name.take(40), Tokens.sha256Hex(token), clock.nowMs())
        save(state.value + device)
        return token
    }

    fun match(token: String?): TrustedDevice? {
        if (token.isNullOrEmpty() || token.length > 200) return null
        val hash = Tokens.sha256Hex(token)
        return state.value.firstOrNull { Tokens.constantTimeEquals(it.tokenHash, hash) }
    }

    @Synchronized
    fun forget(id: String) {
        save(state.value.filterNot { it.id == id })
    }

    private fun save(list: List<TrustedDevice>) {
        state.value = list
        store.put(KEY, json.encodeToString(list))
    }

    private companion object {
        const val KEY = "trusted_devices"
    }
}

/** Tokens other hosts gave this device, keyed by the host's id, so reconnecting needs no tap. */
class KnownHosts(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun get(hostId: String): String? = read()[hostId]

    @Synchronized
    fun put(hostId: String, token: String) {
        store.put(KEY, json.encodeToString(read() + (hostId to token)))
    }

    @Synchronized
    fun clear() {
        store.remove(KEY)
    }

    private fun read(): Map<String, String> = try {
        store.get(KEY)?.let { json.decodeFromString<Map<String, String>>(it) } ?: emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private companion object {
        const val KEY = "known_hosts"
    }
}

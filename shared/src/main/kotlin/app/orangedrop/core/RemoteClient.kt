package app.orangedrop.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class RemoteFile(val id: String, val name: String, val size: Long)

data class RemoteTarget(val host: String, val port: Int, val joinToken: String?) {
    val baseUrl: String get() = "http://$host:$port"
}

object RemoteAddress {
    private val TOKEN = Regex("^[A-Za-z0-9_-]{16,100}$")

    /**
     * Accepts "192.168.1.23", "192.168.1.23:8080", "http://192.168.1.23:8080" or a full join link
     * ("http://192.168.1.23:8080/j/<token>"). Only private/local IP addresses are allowed, so the app
     * never talks to the internet. Returns null for anything unusable.
     */
    fun parse(raw: String): RemoteTarget? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("https://", ignoreCase = true)) return null
        if (s.startsWith("http://", ignoreCase = true)) s = s.substring(7)

        val slash = s.indexOf('/')
        val authority = if (slash >= 0) s.substring(0, slash) else s
        val path = if (slash >= 0) s.substring(slash) else ""

        val host = authority.substringBeforeLast(':', authority)
        val portText = authority.substringAfterLast(':', "")
        if (host.isEmpty() || host.contains(':')) return null
        val port = if (portText.isEmpty()) DEFAULT_PORT else (portText.toIntOrNull() ?: return null)
        if (port !in 1..65535) return null
        if (!PrivateNetwork.isAllowedClient(host)) return null

        var token: String? = null
        if (path.startsWith("/j/")) {
            val candidate = path.removePrefix("/j/").substringBefore('/').substringBefore('?').substringBefore('#')
            if (!TOKEN.matches(candidate)) return null
            token = candidate
        }
        return RemoteTarget(host, port, token)
    }

    const val DEFAULT_PORT = 8080
}

sealed interface ConnectResult {
    data class Ok(val address: String) : ConnectResult
    data object InvalidAddress : ConnectResult
    data object NeedsCode : ConnectResult
    data object WrongPin : ConnectResult
    data object InvalidLink : ConnectResult
    data class Locked(val retryAfterSeconds: Long) : ConnectResult
    data object Unreachable : ConnectResult
    data object NotOrangeDrop : ConnectResult
}

sealed interface ListResult {
    data class Ok(val files: List<RemoteFile>, val canDownload: Boolean) : ListResult
    data object SessionExpired : ListResult
    data object Unreachable : ListResult
}

sealed interface DownloadResult {
    data class Saved(val received: ReceivedFile) : DownloadResult

    /** reason: "cancelled", "interrupted", "incomplete", "session_expired", "not_connected" or "http_<code>". */
    data class Failed(val reason: String) : DownloadResult
}

/**
 * Talks to another OrangeDrop device that is sharing files: signs in with its PIN (or join link),
 * lists its files and downloads them straight to disk. Uses plain HttpURLConnection so it runs
 * unchanged on Android and Windows.
 */
class RemoteClient(private val tracker: TransferTracker) {
    private class Session(val base: String, val cookie: String)

    private class Reply(val code: Int, private val headers: Map<String?, List<String>>, val body: ByteArray) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        fun all(name: String): List<String> =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
    }

    @Volatile
    private var session: Session? = null

    suspend fun connect(rawAddress: String, pin: String): ConnectResult = withContext(Dispatchers.IO) {
        val target = RemoteAddress.parse(rawAddress) ?: return@withContext ConnectResult.InvalidAddress
        val digits = pin.filter { it.isDigit() }
        if (target.joinToken == null && digits.length < 4) return@withContext ConnectResult.NeedsCode
        val base = target.baseUrl
        try {
            var cookie: String? = null
            if (target.joinToken != null) {
                val reply = request("$base/j/${target.joinToken}")
                if (reply.code != 302) return@withContext ConnectResult.NotOrangeDrop
                if (reply.header("Location") == "/") cookie = cookieFrom(reply)
            }
            if (cookie == null) {
                if (digits.length < 4) return@withContext ConnectResult.InvalidLink
                val reply = request("$base/api/pin", "POST", null, """{"pin":"$digits"}""".toByteArray())
                when (reply.code) {
                    200 -> cookie = cookieFrom(reply)
                    401 -> return@withContext ConnectResult.WrongPin
                    429 -> return@withContext ConnectResult.Locked(reply.header("Retry-After")?.toLongOrNull() ?: 60L)
                    else -> return@withContext ConnectResult.NotOrangeDrop
                }
            }
            val signedIn = cookie ?: return@withContext ConnectResult.NotOrangeDrop
            val state = request("$base/api/state", cookie = signedIn)
            if (state.code != 200 || !looksLikeOrangeDrop(state.body)) return@withContext ConnectResult.NotOrangeDrop
            session = Session(base, signedIn)
            ConnectResult.Ok("${target.host}:${target.port}")
        } catch (e: IOException) {
            ConnectResult.Unreachable
        }
    }

    suspend fun listFiles(): ListResult = withContext(Dispatchers.IO) {
        val current = session ?: return@withContext ListResult.SessionExpired
        try {
            val reply = request("${current.base}/api/state", cookie = current.cookie)
            when {
                reply.code == 401 -> ListResult.SessionExpired
                reply.code != 200 -> ListResult.Unreachable
                else -> parseState(reply.body) ?: ListResult.Unreachable
            }
        } catch (e: IOException) {
            ListResult.Unreachable
        }
    }

    /** Streams [file] into [destDir] (never overwriting) and reports progress through the tracker. */
    suspend fun download(file: RemoteFile, destDir: File): DownloadResult = withContext(Dispatchers.IO) {
        val current = session ?: return@withContext DownloadResult.Failed("not_connected")
        val handle = tracker.start(file.name, TransferDirection.UPLOAD, file.size)
        var tmp: File? = null
        try {
            destDir.mkdirs()
            val conn = URL("${current.base}/api/files/${FileNames.percentEncode(file.id)}").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.setRequestProperty("Cookie", current.cookie)
                conn.setRequestProperty("X-OrangeDrop", "1")
                val code = conn.responseCode
                if (code == 401) {
                    handle.fail("session_expired")
                    return@withContext DownloadResult.Failed("session_expired")
                }
                if (code != 200) {
                    handle.fail("http_$code")
                    return@withContext DownloadResult.Failed("http_$code")
                }
                val partial = File(destDir, ".orangedrop-${Tokens.randomHex(6)}.part")
                tmp = partial
                var total = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(partial).use { out ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            if (handle.isCancelled()) throw IOException("cancelled")
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            total += n
                            handle.onBytes(n.toLong())
                        }
                    }
                }
                if (total != file.size) {
                    handle.fail("incomplete")
                    return@withContext DownloadResult.Failed("incomplete")
                }
                val saved = moveUnique(partial, destDir, FileNames.sanitizeSegment(file.name))
                tmp = null
                handle.complete()
                DownloadResult.Saved(ReceivedFile(saved, saved.name, total))
            } finally {
                conn.disconnect()
            }
        } catch (e: IOException) {
            val cancelled = handle.isCancelled()
            handle.abort()
            DownloadResult.Failed(if (cancelled) "cancelled" else "interrupted")
        } finally {
            tmp?.delete()
        }
    }

    fun disconnect() {
        session = null
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private fun cookieFrom(reply: Reply): String? =
        reply.all("Set-Cookie").firstOrNull { it.startsWith("$SESSION_COOKIE=") }?.substringBefore(';')

    private fun looksLikeOrangeDrop(body: ByteArray): Boolean = try {
        Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject["app"]?.jsonPrimitive?.contentOrNull == "OrangeDrop"
    } catch (e: Exception) {
        false
    }

    private fun parseState(body: ByteArray): ListResult.Ok? = try {
        val obj = Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
        val canDownload = obj["canDownload"]?.jsonPrimitive?.booleanOrNull ?: false
        val files = obj["files"]?.jsonArray.orEmpty().mapNotNull { element ->
            val f = element.jsonObject
            val id = f["id"]?.jsonPrimitive?.contentOrNull
            val name = f["name"]?.jsonPrimitive?.contentOrNull
            val size = f["size"]?.jsonPrimitive?.longOrNull
            if (id != null && name != null && size != null) RemoteFile(id, name, size) else null
        }
        ListResult.Ok(files, canDownload)
    } catch (e: Exception) {
        null
    }

    private fun request(url: String, method: String = "GET", cookie: String? = null, body: ByteArray? = null): Reply {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = method
            conn.setRequestProperty("X-OrangeDrop", "1")
            if (cookie != null) conn.setRequestProperty("Cookie", cookie)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code >= 400) conn.errorStream else conn.inputStream
            val bytes = stream?.use { readLimited(it, MAX_BODY_BYTES) } ?: ByteArray(0)
            return Reply(code, conn.headerFields, bytes)
        } finally {
            conn.disconnect()
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < max) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun moveUnique(tmp: File, dir: File, baseName: String): File {
        var counter = 0
        while (true) {
            val dest = File(dir, FileNames.withCounter(baseName, counter))
            try {
                Files.move(tmp.toPath(), dest.toPath())
                return dest
            } catch (e: FileAlreadyExistsException) {
                counter++
                if (counter > MAX_NAME_ATTEMPTS) throw IOException("too many files with the same name")
            }
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 4_000
        const val READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 256 * 1024
        const val MAX_BODY_BYTES = 1_000_000
        const val MAX_NAME_ATTEMPTS = 10_000
    }
}

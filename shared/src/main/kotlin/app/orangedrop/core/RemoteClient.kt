package app.orangedrop.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** [path] keeps the folder structure ('Photos/2024/a.jpg'); equals [name] for a single file. */
data class RemoteFile(val id: String, val name: String, val path: String, val size: Long)

/** [portExplicit] is false when the user typed no port; then 80 is tried first and 8080 as a fallback. */
data class RemoteTarget(
    val host: String,
    val port: Int,
    val joinToken: String?,
    val portExplicit: Boolean = true,
) {
    val baseUrl: String get() = if (port == 80) "http://$host" else "http://$host:$port"
    val display: String get() = if (port == 80) host else "$host:$port"
}

object RemoteAddress {
    private val TOKEN = Regex("^[A-Za-z0-9_-]{16,100}$")

    /**
     * Accepts "192.168.1.23" (port 80, then 8080), "192.168.1.23:8080", "http://192.168.1.23:8080" or a full join link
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
        val portExplicit = portText.isNotEmpty()
        if (port !in 1..65535) return null
        if (!PrivateNetwork.isAllowedClient(host)) return null

        var token: String? = null
        if (path.startsWith("/j/")) {
            val candidate = path.removePrefix("/j/").substringBefore('/').substringBefore('?').substringBefore('#')
            if (!TOKEN.matches(candidate)) return null
            token = candidate
        }
        return RemoteTarget(host, port, token, portExplicit)
    }

    const val DEFAULT_PORT = 80
    const val FALLBACK_PORT = 8080
}

sealed interface ConnectResult {
    data class Ok(val address: String) : ConnectResult
    data object InvalidAddress : ConnectResult
    data object NeedsCode : ConnectResult
    data object WrongPin : ConnectResult
    data object InvalidLink : ConnectResult
    data class Locked(val retryAfterSeconds: Long) : ConnectResult
    data object Denied : ConnectResult
    data object TimedOut : ConnectResult
    data object Cancelled : ConnectResult

    /** The host claimed to know this device but could not prove it. */
    data object UntrustedHost : ConnectResult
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

    /** reason: "cancelled", "interrupted", "incomplete", "no_space", "session_expired", "not_connected" or "http_<code>". */
    data class Failed(val reason: String) : DownloadResult
}

/**
 * Talks to another OrangeDrop device that is sharing files: signs in with its PIN (or join link),
 * lists its files and downloads them straight to disk. Uses plain HttpURLConnection so it runs
 * unchanged on Android and Windows.
 */
class RemoteClient(
    private val tracker: TransferTracker,
    private val knownHosts: KnownHosts? = null,
) {
    private class Session(val base: String, val cookie: String)

    private class Reply(val code: Int, private val headers: Map<String?, List<String>>, val body: ByteArray) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        fun all(name: String): List<String> =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
    }

    @Volatile
    private var session: Session? = null

    @Volatile
    private var cancelRequested = false

    /** Signs in with the code (or a pasted join link). */
    suspend fun connect(rawAddress: String, pin: String): ConnectResult = withContext(Dispatchers.IO) {
        cancelRequested = false
        val target = RemoteAddress.parse(rawAddress) ?: return@withContext ConnectResult.InvalidAddress
        val digits = pin.filter { it.isDigit() }
        if (target.joinToken == null && digits.length < 4) return@withContext ConnectResult.NeedsCode
        firstReachable(target) { t -> connectWithCode(t, digits) }
    }

    /**
     * Signs in without a code: asks the other device for access and waits until its user taps Allow.
     * Gives up after about a minute and a half, or when [cancelConnect] is called.
     */
    suspend fun connectByRequest(rawAddress: String, deviceName: String): ConnectResult = withContext(Dispatchers.IO) {
        cancelRequested = false
        val target = RemoteAddress.parse(rawAddress) ?: return@withContext ConnectResult.InvalidAddress
        firstReachable(target) { t -> requestAndWait(t, deviceName) }
    }

    fun cancelConnect() {
        cancelRequested = true
    }

    private suspend fun firstReachable(
        target: RemoteTarget,
        attempt: suspend (RemoteTarget) -> ConnectResult,
    ): ConnectResult {
        val ports = if (target.portExplicit) listOf(target.port) else listOf(RemoteAddress.DEFAULT_PORT, RemoteAddress.FALLBACK_PORT)
        for (port in ports) {
            val result = try {
                attempt(target.copy(port = port))
            } catch (e: IOException) {
                ConnectResult.Unreachable
            }
            if (result !is ConnectResult.Unreachable) return result
        }
        return ConnectResult.Unreachable
    }

    private fun connectWithCode(target: RemoteTarget, digits: String): ConnectResult {
        val base = target.baseUrl
        var cookie: String? = null
        if (target.joinToken != null) {
            val reply = request("$base/j/${target.joinToken}")
            if (reply.code != 302) return ConnectResult.NotOrangeDrop
            if (reply.header("Location") == "/") cookie = cookieFrom(reply)
        }
        if (cookie == null) {
            if (digits.length < 4) return ConnectResult.InvalidLink
            val reply = request("$base/api/pin", "POST", null, """{"pin":"$digits"}""".toByteArray())
            when (reply.code) {
                200 -> cookie = cookieFrom(reply)
                401 -> return ConnectResult.WrongPin
                429 -> return ConnectResult.Locked(reply.header("Retry-After")?.toLongOrNull() ?: 60L)
                else -> return ConnectResult.NotOrangeDrop
            }
        }
        return finishSignIn(target, cookie)
    }

    private suspend fun requestAndWait(target: RemoteTarget, deviceName: String): ConnectResult {
        val base = target.baseUrl
        val hostId = parseObject(request("$base/api/hello").body)?.text("hostId")
        val known = hostId?.let { knownHosts?.get(it) }

        // A host that remembered us gets a signed one-time challenge; no secret is ever sent.
        var challengeNonce: String? = null
        if (known != null) {
            val challenge = request("$base/api/challenge")
            if (challenge.code == 200) challengeNonce = parseObject(challenge.body)?.text("nonce")
        }
        val sentNonce = challengeNonce
        val sentProof = if (known != null && sentNonce != null) TrustCrypto.proof(known.key, sentNonce) else null

        // A fresh key pair lets the host offer to remember us through key agreement.
        val ephemeral = if (knownHosts != null) TrustCrypto.newKeyPair() else null

        val fields = buildMap<String, JsonElement> {
            put("name", JsonPrimitive(deviceName))
            if (ephemeral != null) put("clientPub", JsonPrimitive(TrustCrypto.toB64(ephemeral.publicEncoded)))
            if (known != null && sentNonce != null && sentProof != null) {
                put("trustRef", JsonPrimitive(known.ref))
                put("nonce", JsonPrimitive(sentNonce))
                put("proof", JsonPrimitive(sentProof))
            }
        }
        val created = request("$base/api/request", "POST", null, JsonObject(fields).toString().toByteArray(Charsets.UTF_8))
        when (created.code) {
            202 -> Unit
            429 -> return ConnectResult.Locked(created.header("Retry-After")?.toLongOrNull() ?: 60L)
            else -> return ConnectResult.NotOrangeDrop
        }
        val id = parseObject(created.body)?.text("id") ?: return ConnectResult.NotOrangeDrop

        val deadline = System.currentTimeMillis() + REQUEST_WAIT_MS
        var failures = 0
        while (System.currentTimeMillis() < deadline) {
            if (cancelRequested) return ConnectResult.Cancelled
            try {
                val poll = request("$base/api/request/$id")
                failures = 0
                when (poll.code) {
                    200 -> {
                        val answer = parseObject(poll.body)
                        when (answer?.text("status")) {
                            "approved" -> {
                                val hostProof = answer?.text("hostProof")
                                if (hostProof != null) {
                                    // The host says it recognised us, so it must prove it knows our key.
                                    val expected = if (known != null && sentNonce != null) TrustCrypto.hostProof(known.key, sentNonce) else null
                                    if (expected == null || !Tokens.constantTimeEquals(expected, hostProof)) {
                                        return ConnectResult.UntrustedHost
                                    }
                                }
                                rememberHost(hostId, ephemeral, answer?.text("trustRef"), answer?.text("hostPub"))
                                return finishSignIn(target, cookieFrom(poll))
                            }
                            "denied" -> return ConnectResult.Denied
                            else -> Unit
                        }
                    }
                    404 -> return ConnectResult.TimedOut
                    else -> return ConnectResult.NotOrangeDrop
                }
            } catch (e: IOException) {
                failures++
                if (failures >= 3) return ConnectResult.Unreachable
            }
            delay(POLL_INTERVAL_MS)
        }
        return ConnectResult.TimedOut
    }

    /** Finishes the key agreement after the host chose "remember"; any problem just means "not remembered". */
    private fun rememberHost(hostId: String?, ephemeral: EphemeralKeys?, ref: String?, hostPublicKey: String?) {
        if (hostId == null || ephemeral == null || ref == null || hostPublicKey == null) return
        try {
            val key = TrustCrypto.deriveKey(ephemeral, TrustCrypto.fromB64(hostPublicKey))
            knownHosts?.put(hostId, ref, key)
        } catch (e: GeneralSecurityException) {
            // not remembered
        } catch (e: IllegalArgumentException) {
            // not remembered
        }
    }

    private fun parseObject(body: ByteArray): JsonObject? = try {
        Json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.text(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

    /** Measures the real speed of this connection by downloading [megabytes] of filler. Bytes per second, or null. */
    suspend fun speedTest(megabytes: Int = 16): Long? = withContext(Dispatchers.IO) {
        val current = session ?: return@withContext null
        try {
            val conn = URL("${current.base}/api/speedtest?mb=$megabytes").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.setRequestProperty("Cookie", current.cookie)
                conn.setRequestProperty("X-OrangeDrop", "1")
                if (conn.responseCode != 200) return@withContext null
                val started = System.nanoTime()
                var total = 0L
                conn.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                    }
                }
                val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                if (total <= 0 || seconds <= 0.0) null else (total / seconds).toLong()
            } finally {
                conn.disconnect()
            }
        } catch (e: IOException) {
            null
        }
    }

    private fun finishSignIn(target: RemoteTarget, cookie: String?): ConnectResult {
        val signedIn = cookie ?: return ConnectResult.NotOrangeDrop
        val state = request("${target.baseUrl}/api/state", cookie = signedIn)
        if (state.code != 200 || !looksLikeOrangeDrop(state.body)) return ConnectResult.NotOrangeDrop
        session = Session(target.baseUrl, signedIn)
        return ConnectResult.Ok(target.display)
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

    /**
     * Streams [file] into [destDir] keeping its folder structure (never overwriting, never leaving
     * [destDir]). A dropped connection is resumed from where it stopped, a few times.
     */
    suspend fun download(file: RemoteFile, destDir: File): DownloadResult = downloadResuming(file, destDir, null)

    /** [resumeFrom] is a partial file from an earlier attempt; its bytes are kept and only the rest is fetched. */
    internal suspend fun downloadResuming(file: RemoteFile, destDir: File, resumeFrom: File?): DownloadResult =
        withContext(Dispatchers.IO) {
            val current = session ?: return@withContext DownloadResult.Failed("not_connected")
            val target = try {
                SafePaths.resolve(destDir, file.path)
            } catch (e: InvalidUploadPath) {
                return@withContext DownloadResult.Failed("invalid_name")
            }
            val dir = target.parentFile ?: return@withContext DownloadResult.Failed("invalid_name")
            val handle = tracker.start(file.name, TransferDirection.UPLOAD, file.size)
            val progress = Progress()
            var leftover: File? = resumeFrom
            var failures = 0
            try {
                dir.mkdirs()
                val free = dir.usableSpace
                if (free != 0L && free < file.size + MIN_FREE_BYTES) {
                    handle.fail("no_space")
                    return@withContext DownloadResult.Failed("no_space")
                }
                val partial = resumeFrom ?: File(dir, ".orangedrop-${Tokens.randomHex(6)}.part")
                leftover = partial
                while (true) {
                    if (handle.isCancelled()) throw IOException("cancelled")
                    var have = if (partial.isFile) partial.length() else 0L
                    if (have > file.size) {
                        partial.delete()
                        have = 0L
                    }
                    if (have > progress.counted) {
                        handle.onBytes(have - progress.counted)
                        progress.counted = have
                    }
                    val outcome = try {
                        fetchOnce(current, file, partial, have, handle, progress)
                    } catch (e: IOException) {
                        if (handle.isCancelled()) throw e
                        failures++
                        if (failures > MAX_RESUMES) throw e
                        delay(RESUME_DELAY_MS)
                        continue
                    }
                    when (outcome) {
                        FetchOutcome.Done -> break
                        FetchOutcome.Incomplete -> {
                            failures++
                            if (failures > MAX_RESUMES) {
                                handle.fail("incomplete")
                                return@withContext DownloadResult.Failed("incomplete")
                            }
                            delay(RESUME_DELAY_MS)
                        }
                        FetchOutcome.SessionExpired -> {
                            handle.fail("session_expired")
                            return@withContext DownloadResult.Failed("session_expired")
                        }
                        is FetchOutcome.Http -> {
                            handle.fail("http_${outcome.code}")
                            return@withContext DownloadResult.Failed("http_${outcome.code}")
                        }
                    }
                }
                val saved = moveUnique(partial, dir, target.name)
                leftover = null
                handle.complete()
                val relative = destDir.canonicalFile.toPath().relativize(saved.canonicalFile.toPath())
                    .toString().replace('\\', '/')
                DownloadResult.Saved(ReceivedFile(saved, relative, saved.length()))
            } catch (e: IOException) {
                val cancelled = handle.isCancelled()
                handle.abort()
                DownloadResult.Failed(if (cancelled) "cancelled" else "interrupted")
            } finally {
                leftover?.delete()
            }
        }

    private class Progress(var counted: Long = 0)

    private sealed interface FetchOutcome {
        data object Done : FetchOutcome
        data object Incomplete : FetchOutcome
        data object SessionExpired : FetchOutcome
        data class Http(val code: Int) : FetchOutcome
    }

    /** One HTTP request for the missing part of [file]; appends to [partial] when the server honours the range. */
    private fun fetchOnce(
        session: Session,
        file: RemoteFile,
        partial: File,
        have: Long,
        handle: TransferHandle,
        progress: Progress,
    ): FetchOutcome {
        val conn = URL("${session.base}/api/files/${FileNames.percentEncode(file.id)}").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Cookie", session.cookie)
            conn.setRequestProperty("X-OrangeDrop", "1")
            if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
            val code = conn.responseCode
            if (code == 401) return FetchOutcome.SessionExpired
            if (code == 416 && have == file.size) return FetchOutcome.Done
            if (code != 200 && code != 206) return FetchOutcome.Http(code)
            val append = code == 206
            if (append && conn.getHeaderField("Content-Range")?.startsWith("bytes $have-") != true) {
                return FetchOutcome.Http(code)
            }
            conn.inputStream.use { input ->
                FileOutputStream(partial, append).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (handle.isCancelled()) throw IOException("cancelled")
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        progress.counted += n
                        handle.onBytes(n.toLong())
                    }
                }
            }
            return if (partial.length() == file.size) FetchOutcome.Done else FetchOutcome.Incomplete
        } finally {
            conn.disconnect()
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
            val path = f["path"]?.jsonPrimitive?.contentOrNull ?: name
            if (id != null && name != null && size != null && path != null) RemoteFile(id, name, path, size) else null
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
        const val MAX_RESUMES = 3
        const val MIN_FREE_BYTES = 16L * 1024 * 1024
        const val RESUME_DELAY_MS = 1_500L
        const val REQUEST_WAIT_MS = 95_000L
        const val POLL_INTERVAL_MS = 1_000L
        const val READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 256 * 1024
        const val MAX_BODY_BYTES = 1_000_000
        const val MAX_NAME_ATTEMPTS = 10_000
    }
}

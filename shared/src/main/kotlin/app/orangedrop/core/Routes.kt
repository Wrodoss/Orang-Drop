package app.orangedrop.core

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.response.respondOutputStream
import java.io.BufferedInputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val SESSION_COOKIE = "od_session"
internal const val CSRF_HEADER = "X-OrangeDrop"

private const val CSP = "default-src 'none'; script-src 'self'; style-src 'self'; " +
    "img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"

private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
private val InsufficientStorage = HttpStatusCode(507, "Insufficient Storage")

@Serializable
internal data class PinRequest(val pin: String = "")

@Serializable
internal data class ErrorBody(val error: String, val retryAfterSeconds: Long? = null)

@Serializable
internal data class OkBody(val ok: Boolean = true)

@Serializable
internal data class AccessRequestBody(
    val name: String? = null,
    val clientPub: String? = null,
    val trustRef: String? = null,
    val nonce: String? = null,
    val proof: String? = null,
)

@Serializable
internal data class ChallengeDto(val nonce: String)

@Serializable
internal data class AccessCreatedDto(val id: String, val expiresInSeconds: Long)

@Serializable
internal data class AccessStatusDto(
    val status: String,
    val trustRef: String? = null,
    val hostPub: String? = null,
    val hostProof: String? = null,
)

@Serializable
internal data class HelloDto(val app: String = "OrangeDrop", val hostId: String)

@Serializable
internal data class FileDto(val id: String, val name: String, val path: String, val size: Long, val mime: String)

@Serializable
internal data class TransferDto(
    val id: String,
    val name: String,
    val direction: String,
    val total: Long?,
    val done: Long,
    val speed: Long,
    val eta: Long?,
)

@Serializable
internal data class SavedDto(val name: String, val size: Long)

@Serializable
internal data class StateDto(
    val app: String = "OrangeDrop",
    val version: Int = 1,
    val canDownload: Boolean,
    val canUpload: Boolean,
    val maxUploadBytes: Long,
    val revision: Long,
    val files: List<FileDto>,
    val transfers: List<TransferDto>,
)

internal fun Application.orangeModule(core: ServerCore) {
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Referrer-Policy", "no-referrer")
        header("X-Frame-Options", "DENY")
        header("Content-Security-Policy", CSP)
        header("Cross-Origin-Resource-Policy", "same-origin")
        header("Cross-Origin-Opener-Policy", "same-origin")
        header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()")
    }

    routing {
        // ---- public: the page itself carries no secrets -------------------------------------------
        get("/") {
            if (!call.guard(core)) return@get
            call.respondAsset("index.html")
        }

        get("/assets/{name}") {
            if (!call.guard(core)) return@get
            call.respondAsset(call.parameters["name"].orEmpty())
        }

        // Public: lets a client recognise this host (no secrets).
        get("/api/hello") {
            if (!call.guard(core)) return@get
            call.respondJson(HttpStatusCode.OK, HelloDto(hostId = core.hostId))
        }

        // A one-time value a remembered device signs to prove it owns its key (nothing secret is sent).
        get("/api/challenge") {
            if (!call.guard(core)) return@get
            val nonce = core.auth.newChallenge(call.request.origin.remoteAddress)
            if (nonce == null) {
                call.respondJson(HttpStatusCode.TooManyRequests, ErrorBody("locked"))
            } else {
                call.respondJson(HttpStatusCode.OK, ChallengeDto(nonce))
            }
        }

        // ---- authentication ------------------------------------------------------------------------
        get("/j/{token}") {
            if (!call.guard(core)) return@get
            val result = core.auth.joinWithToken(
                call.parameters["token"].orEmpty(),
                call.request.origin.remoteAddress,
                call.request.headers[HttpHeaders.UserAgent].orEmpty(),
            )
            when (result) {
                is AuthResult.Granted -> {
                    call.startSession(core, result, viaQr = true)
                    call.respondRedirect("/")
                }
                is AuthResult.Locked -> {
                    call.response.header(HttpHeaders.RetryAfter, result.retryAfterSeconds.toString())
                    call.respondRedirect("/#locked")
                }
                AuthResult.Denied -> call.respondRedirect("/#invalid")
            }
        }

        post("/api/pin") {
            if (!call.guard(core) || !call.csrfOk()) return@post
            val text = call.receiveSmallText() ?: return@post
            val request = try {
                json.decodeFromString<PinRequest>(text)
            } catch (e: Exception) {
                call.respondJson(HttpStatusCode.BadRequest, ErrorBody("bad_request"))
                return@post
            }
            val result = core.auth.verifyPin(
                request.pin,
                call.request.origin.remoteAddress,
                call.request.headers[HttpHeaders.UserAgent].orEmpty(),
            )
            when (result) {
                is AuthResult.Granted -> {
                    call.startSession(core, result, viaQr = false)
                    call.respondJson(HttpStatusCode.OK, OkBody())
                }
                is AuthResult.Locked -> {
                    call.response.header(HttpHeaders.RetryAfter, result.retryAfterSeconds.toString())
                    call.respondJson(
                        HttpStatusCode.TooManyRequests,
                        ErrorBody("locked", result.retryAfterSeconds),
                    )
                }
                AuthResult.Denied -> call.respondJson(HttpStatusCode.Unauthorized, ErrorBody("invalid_pin"))
            }
        }

        // "Ask for access": no code needed, the host taps Allow. Works for the app and for browsers.
        post("/api/request") {
            if (!call.guard(core) || !call.csrfOk()) return@post
            val text = call.receiveSmallText() ?: return@post
            val body = try {
                json.decodeFromString<AccessRequestBody>(text)
            } catch (e: Exception) {
                AccessRequestBody()
            }
            val proof = if (body.trustRef != null && body.nonce != null && body.proof != null) {
                TrustProof(body.trustRef, body.nonce, body.proof)
            } else {
                null
            }
            val result = core.auth.requestAccess(
                call.request.origin.remoteAddress,
                call.request.headers[HttpHeaders.UserAgent].orEmpty(),
                body.name,
                proof,
                body.clientPub,
            )
            when (result) {
                is RequestResult.Created -> {
                    core.touch()
                    call.respondJson(HttpStatusCode.Accepted, AccessCreatedDto(result.id, result.expiresInSeconds))
                }
                is RequestResult.Locked -> {
                    call.response.header(HttpHeaders.RetryAfter, result.retryAfterSeconds.toString())
                    call.respondJson(HttpStatusCode.TooManyRequests, ErrorBody("locked", result.retryAfterSeconds))
                }
            }
        }

        get("/api/request/{id}") {
            if (!call.guard(core)) return@get
            val result = core.auth.pollRequest(call.parameters["id"].orEmpty(), call.request.origin.remoteAddress)
            when (result) {
                RequestPoll.Pending -> call.respondJson(HttpStatusCode.OK, AccessStatusDto("pending"))
                is RequestPoll.Approved -> {
                    call.startSession(core, result.granted, viaQr = false)
                    call.respondJson(
                        HttpStatusCode.OK,
                        AccessStatusDto("approved", result.trust?.ref, result.trust?.hostPublicKey, result.hostProof),
                    )
                }
                RequestPoll.Denied -> call.respondJson(HttpStatusCode.OK, AccessStatusDto("denied"))
                RequestPoll.Unknown -> call.respondJson(HttpStatusCode.NotFound, ErrorBody("unknown"))
            }
        }

        post("/api/logout") {
            if (!call.guard(core) || !call.csrfOk()) return@post
            core.auth.logout(call.request.cookies[SESSION_COOKIE])
            call.response.cookies.append(sessionCookie("", maxAgeSeconds = 0))
            call.respondJson(HttpStatusCode.OK, OkBody())
        }

        // ---- authenticated API ---------------------------------------------------------------------
        get("/api/state") {
            call.authed(core) ?: return@get
            val config = core.config
            val body = StateDto(
                canDownload = config.allowDownload,
                canUpload = config.allowUpload,
                maxUploadBytes = config.maxUploadBytes,
                revision = core.shares.revision,
                files = if (config.allowDownload) {
                    core.shares.files.value.map { FileDto(it.id, it.name, it.path, it.size, it.mimeType) }
                } else {
                    emptyList()
                },
                transfers = core.tracker.active.value.map {
                    TransferDto(
                        it.id, it.name, it.direction.name.lowercase(), it.totalBytes,
                        it.doneBytes, it.speedBytesPerSec, it.etaSeconds,
                    )
                },
            )
            call.respondJson(HttpStatusCode.OK, body)
        }

        get("/api/files/{id}") {
            call.authed(core) ?: return@get
            if (!core.config.allowDownload) {
                call.respondJson(HttpStatusCode.Forbidden, ErrorBody("download_disabled"))
                return@get
            }
            val file = core.shares.get(call.parameters["id"].orEmpty())
            if (file == null) {
                call.respondJson(HttpStatusCode.NotFound, ErrorBody("not_found"))
                return@get
            }
            call.respondDownload(core, file)
        }

        // Sends zeros so the other device can measure the real speed of this connection.
        get("/api/speedtest") {
            call.authed(core) ?: return@get
            val megabytes = (call.request.queryParameters["mb"]?.toIntOrNull() ?: 16).coerceIn(1, 64)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondOutputStream(ContentType.Application.OctetStream) {
                val out = this
                withContext(Dispatchers.IO) {
                    val chunk = ByteArray(256 * 1024)
                    repeat(megabytes * 4) { out.write(chunk) }
                }
            }
        }

        // Everything that is shared, as one zip with the folder structure kept.
        get("/api/zip") {
            call.authed(core) ?: return@get
            if (!core.config.allowDownload) {
                call.respondJson(HttpStatusCode.Forbidden, ErrorBody("download_disabled"))
                return@get
            }
            val files = core.shares.files.value
            if (files.isEmpty()) {
                call.respondJson(HttpStatusCode.NotFound, ErrorBody("nothing_shared"))
                return@get
            }
            val handle = core.tracker.start("OrangeDrop.zip", TransferDirection.DOWNLOAD, files.sumOf { it.size })
            call.response.header(HttpHeaders.ContentDisposition, FileNames.attachment("OrangeDrop.zip"))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            try {
                call.respondOutputStream(ContentType.Application.Zip) {
                    val out = this
                    withContext(Dispatchers.IO) { ZipWriter.write(out, files, handle) }
                }
                handle.complete()
            } catch (e: Throwable) {
                handle.abort()
                throw e
            }
        }

        post("/api/upload") {
            call.authed(core) ?: return@post
            if (!call.csrfOk()) return@post
            val store = core.uploads
            if (!core.config.allowUpload || store == null) {
                call.respondJson(HttpStatusCode.Forbidden, ErrorBody("upload_disabled"))
                return@post
            }
            val name = call.request.queryParameters["name"]
            if (name.isNullOrBlank() || name.length > 1024) {
                call.respondJson(HttpStatusCode.BadRequest, ErrorBody("invalid_name"))
                return@post
            }
            val declared = call.request.contentLength()
            val displayName = name.replace('\\', '/').substringAfterLast('/')
            val handle = core.tracker.start(displayName, TransferDirection.UPLOAD, declared)
            try {
                val saved = store.save(name, call.receiveChannel(), declared, handle)
                handle.complete()
                core.emit(ServerEvent.FileReceived(saved.file.name, saved.sizeBytes, saved.file, saved.relativePath))
                call.respondJson(HttpStatusCode.Created, SavedDto(saved.file.name, saved.sizeBytes))
            } catch (e: UploadException) {
                if (e is UploadException.Cancelled) handle.abort() else handle.fail(e.message ?: "error")
                val (status, code) = when (e) {
                    is UploadException.InvalidName -> HttpStatusCode.BadRequest to "invalid_name"
                    is UploadException.TooLarge -> HttpStatusCode.PayloadTooLarge to "too_large"
                    is UploadException.InsufficientStorage -> InsufficientStorage to "insufficient_storage"
                    is UploadException.Incomplete -> HttpStatusCode.BadRequest to "incomplete"
                    is UploadException.Cancelled -> HttpStatusCode.Conflict to "cancelled"
                }
                call.respondJson(status, ErrorBody(code))
            } catch (e: Throwable) {
                handle.abort()
                throw e
            }
        }
    }
}

// ---- helpers ---------------------------------------------------------------------------------------

private suspend fun ApplicationCall.guard(core: ServerCore): Boolean {
    if (!core.hostAllowed(request.headers[HttpHeaders.Host])) {
        respondText("Forbidden", ContentType.Text.Plain, HttpStatusCode.Forbidden)
        return false
    }
    if (core.clientFilter(request.origin.remoteAddress)) return true
    respondText("Forbidden", ContentType.Text.Plain, HttpStatusCode.Forbidden)
    return false
}

/** Guard + session check. Responds 401 and returns null when the caller is not signed in. */
private suspend fun ApplicationCall.authed(core: ServerCore): SessionInfo? {
    if (!guard(core)) return null
    val session = core.auth.authenticate(request.cookies[SESSION_COOKIE], request.origin.remoteAddress)
    if (session == null) {
        respondJson(HttpStatusCode.Unauthorized, ErrorBody("unauthorized"))
        return null
    }
    core.touch()
    return session
}

/**
 * State-changing requests need a custom header. A cross-site page cannot add it without a CORS
 * preflight, and this server answers none, so together with SameSite=Strict this blocks CSRF.
 */
private suspend fun ApplicationCall.csrfOk(): Boolean {
    if (request.headers[CSRF_HEADER] == "1") return true
    respondJson(HttpStatusCode.Forbidden, ErrorBody("csrf"))
    return false
}

private suspend fun ApplicationCall.receiveSmallText(): String? {
    val declared = request.contentLength()
    if (declared != null && declared > 1024) {
        respondJson(HttpStatusCode.PayloadTooLarge, ErrorBody("too_large"))
        return null
    }
    val text = receiveText()
    if (text.length > 1024) {
        respondJson(HttpStatusCode.PayloadTooLarge, ErrorBody("too_large"))
        return null
    }
    return text
}

private fun sessionCookie(value: String, maxAgeSeconds: Int): Cookie = Cookie(
    name = SESSION_COOKIE,
    value = value,
    maxAge = maxAgeSeconds,
    path = "/",
    httpOnly = true,
    extensions = mapOf("SameSite" to "Strict"),
)

private fun ApplicationCall.startSession(core: ServerCore, granted: AuthResult.Granted, viaQr: Boolean) {
    val maxAge = (core.config.auth.sessionMaxMs / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    response.cookies.append(sessionCookie(granted.sessionToken, maxAge))
    core.touch()
    core.emit(
        ServerEvent.DeviceJoined(
            label = DeviceLabel.fromUserAgent(granted.session.userAgent),
            address = granted.session.remoteAddress,
            viaQr = viaQr,
        ),
    )
}

private suspend inline fun <reified T> ApplicationCall.respondJson(status: HttpStatusCode, body: T) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(json.encodeToString(body), ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondAsset(name: String) {
    val asset = WebAssets.get(name)
    if (asset == null) {
        respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
        return
    }
    response.header(HttpHeaders.CacheControl, "no-cache")
    respondBytes(asset.bytes, ContentType.parse(asset.contentType))
}

private suspend fun ApplicationCall.respondDownload(core: ServerCore, file: SharedFile) {
    val total = try {
        file.source.size
    } catch (e: Exception) {
        respondJson(HttpStatusCode.NotFound, ErrorBody("not_found"))
        return
    }
    val range = RangeParser.parse(request.headers[HttpHeaders.Range], total)
    val start: Long
    val end: Long
    var partial = false
    when (range) {
        RangeResult.Unsatisfiable -> {
            response.header(HttpHeaders.ContentRange, "bytes */$total")
            respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return
        }
        is RangeResult.Partial -> {
            start = range.start
            end = range.end
            partial = true
        }
        RangeResult.None -> {
            start = 0
            end = total - 1
        }
    }
    val length = end - start + 1
    val contentType = ContentType.parse(file.mimeType)

    if (length <= 0) {
        response.header(HttpHeaders.ContentDisposition, FileNames.attachment(file.name))
        response.header(HttpHeaders.CacheControl, "no-store")
        respondBytes(ByteArray(0), contentType)
        return
    }

    val input = try {
        file.source.open(start)
    } catch (e: IOException) {
        respondJson(HttpStatusCode.NotFound, ErrorBody("not_found"))
        return
    }
    val handle = core.tracker.start(file.name, TransferDirection.DOWNLOAD, length)
    val stream = LimitedProgressInputStream(BufferedInputStream(input, 256 * 1024), length, handle)
    val headers = Headers.build {
        append(HttpHeaders.ContentDisposition, FileNames.attachment(file.name))
        append(HttpHeaders.AcceptRanges, "bytes")
        append(HttpHeaders.CacheControl, "no-store")
        if (partial) append(HttpHeaders.ContentRange, "bytes $start-$end/$total")
    }
    respond(
        StreamContent(
            stream = stream,
            length = length,
            contentType = contentType,
            status = if (partial) HttpStatusCode.PartialContent else HttpStatusCode.OK,
            headers = headers,
        ),
    )
}

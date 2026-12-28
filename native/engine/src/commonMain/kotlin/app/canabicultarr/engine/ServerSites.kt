package app.canabicultarr.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.plugin
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.request.parameter
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.fromHttpToGmtDate
import io.ktor.utils.io.readBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val DEFAULT_PAYLOAD_LIMIT = 1024L * 1024
private const val MAX_RETRY_SECONDS = 86_400L

/** The paired host owns the HTTP engine. Remote errors never switch to a local profile. */
internal class ServerSites(
    origin: Url,
    engine: HttpClientEngine,
    val session: NativeSession? = null,
    val clock: Clock = Clock.System,
) : AutoCloseable {
    val address = origin.toString().trimEnd('/')

    init {
        require(session == null || session.origin == address)
        require(origin.protocol == URLProtocol.HTTPS && origin.host.isNotBlank())
        require(origin.user == null && origin.password == null && origin.parameters.isEmpty())
        require(origin.encodedPath in listOf("", "/") && origin.fragment.isEmpty())
    }

    val baseUrl = "$address/api/v1"
    private val endpoint = "$baseUrl/sites"
    val mobileUrl = if (session == null) "$baseUrl/account/mobile-devices" else "$baseUrl/native"
    val json = Json { ignoreUnknownKeys = true }
    val client = HttpClient(engine) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 15_000 }
    }

    init {
        if (session != null) client.plugin(HttpSend).intercept { request ->
            if (!request.url.build().toString().startsWith("$mobileUrl/")) throw SyncFailure(403)
            if (session.expired(clock)) throw SyncFailure(401)
            request.bearerAuth(session.token)
            execute(request)
        }
    }

    @Serializable private data class Links(val next: String? = null)
    @Serializable private data class Page(val data: List<Site>, val links: Links)
    @Serializable private data class Created(val data: Site)

    private suspend fun HttpResponse.payload(maxBytes: Long = DEFAULT_PAYLOAD_LIMIT): String {
        val body = bodyAsChannel().readBuffer(maxBytes + 1).readByteArray()
        require(body.size <= maxBytes)
        return body.decodeToString(throwOnInvalidSequence = true)
    }

    suspend fun execute(request: SiteRequest): SiteResult {
        val command = request.validated() ?: return request.invalid()
        return try {
            val statement = when (command) {
                is SiteRequest.ListPage -> client.prepareGet(endpoint) {
                    accept(ContentType.Application.Json)
                    parameter("page", command.page)
                    parameter("per_page", command.perPage)
                }
                is SiteRequest.Create -> client.preparePost(endpoint) {
                    accept(ContentType.Application.Json)
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(command))
                }
            }
            statement.execute { response ->
                val status = response.status.value
                when {
                    status == 200 && command is SiteRequest.ListPage -> {
                        val page = json.decodeFromString<Page>(response.payload())
                        require(page.data.size <= command.perPage)
                        SiteResult(status, page.data, hasNext = page.links.next != null)
                    }
                    status == 201 && command is SiteRequest.Create ->
                        SiteResult(status, listOf(json.decodeFromString<Created>(response.payload()).data))
                    status == 409 -> SiteResult(status, error = "locations.errors.nameTaken")
                    status == 422 -> request.invalid()
                    status == 401 || status == 403 -> SiteResult(status, error = "accessDenied")
                    else -> SiteResult(502, error = "invalidServerResponse")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            SiteResult(502, error = "invalidServerResponse")
        } catch (_: Exception) {
            SiteResult(503, error = "serverUnavailable")
        }
    }

    @Serializable data class Envelope<T>(val data: T)
    @Serializable private data class EventId(val id: String)

    suspend fun journalAccess(page: Int = 1, version: String? = null): JournalAccess =
        catalogPage("offline-sites", page, version)

    suspend inline fun <reified T> catalogPage(path: String, page: Int, version: String?): T = try {
        mobile<T>(client.prepareGet("$mobileUrl/$path") {
            accept(ContentType.Application.Json)
            if (version != null) parameter("version", version)
            if (page > 1) parameter("page", page)
        })
    } catch (failure: SyncFailure) {
        // These read endpoints use 409 only when the granted directory has changed.
        if (failure.status == 409) throw SyncFailure(403)
        throw failure
    }

    suspend fun createFirstSite(directory: JournalAccess, name: String): RemoteSite = mobile(
        client.preparePost("$mobileUrl/first-site") {
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(mapOf(
                "account_id" to directory.accountId, "device_id" to directory.deviceId,
                "version" to directory.version, "name" to name,
            )))
        }
    )

    suspend fun uploadNote(note: NoteUpload): Uuid = mobile<EventId>(
        client.preparePost("$mobileUrl/journal-notes") {
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(note))
        }
    ).id.let { Uuid.parseOrNull(it) ?: throw SyncFailure(502) }

    // A bad proxy header must neither break the queue nor postpone retries indefinitely.
    private fun HttpResponse.retryDelayMillis(): Long {
        val value = headers[HttpHeaders.RetryAfter]?.trim()?.takeIf { it.length in 1..64 } ?: return 0
        if (value.all { it in '0'..'9' }) {
            val seconds = value.toLongOrNull() ?: return 0
            return seconds.coerceAtMost(MAX_RETRY_SECONDS) * 1_000
        }
        val date = runCatching { value.fromHttpToGmtDate().timestamp }.getOrNull() ?: return 0
        return (date - clock.now().toEpochMilliseconds()).coerceIn(0, MAX_RETRY_SECONDS * 1_000)
    }

    suspend inline fun <reified T> mobile(
        statement: HttpStatement, maxBytes: Long = DEFAULT_PAYLOAD_LIMIT,
    ): T = fetch(statement) { response ->
        val status = response.status.value
        if (status == 429 || status == 503) throw SyncFailure(status, retryAfterMillis = response.retryDelayMillis())
        if (status != 200 && status != 201) throw SyncFailure(status)
        json.decodeFromString<Envelope<T>>(response.payload(maxBytes)).data
    }

    suspend fun <T> fetch(statement: HttpStatement, handle: suspend (HttpResponse) -> T): T = try {
        statement.execute { response ->
            // A gateway's HTTP 502 is an outage. A locally rejected payload also uses 502.
            val status = response.status.value
            if (status == 502) throw SyncFailure(status, unavailable = true)
            handle(response)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SyncFailure) {
        throw failure
    } catch (_: IllegalArgumentException) {
        throw SyncFailure(502)
    } catch (_: Exception) {
        throw SyncFailure(503)
    }

    override fun close() = client.close()
}

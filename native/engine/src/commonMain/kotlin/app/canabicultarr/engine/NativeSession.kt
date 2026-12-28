package app.canabicultarr.engine

import io.ktor.client.request.accept
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

private val instancePattern = Regex("""https://(?:[a-zA-Z0-9._-]+|\[[0-9a-fA-F:]+])(?::[0-9]{1,5})?/?""")
internal val pairingCode = Regex("[A-Za-z0-9_-]{43}")
private const val separator = "/#native-pairing="

internal fun instanceOrigin(address: String): Url {
    val value = address.trim()
    require(value.length <= 320 && instancePattern.matches(value))
    val origin = try {
        Url(value)
    } catch (_: io.ktor.http.URLParserException) {
        throw IllegalArgumentException("Invalid server address")
    }
    require(origin.host.isNotBlank() && origin.port in 1..65535)
    return origin
}

internal class NativeLink(val origin: Url, val code: String) {
    companion object {
        fun parse(input: String): NativeLink {
            val value = input.trim()
            val address = value.substringBefore(separator)
            val code = value.substringAfter(separator, "")
            require(!address.endsWith('/') && pairingCode.matches(code))
            return NativeLink(instanceOrigin(address), code)
        }
    }
}

// Neither the session nor the exchange response should stringify credentials.
@Serializable
internal class NativeSession(
    val origin: String,
    val installationId: String,
    val accountId: String,
    val deviceId: String,
    val expiresAt: String,
    val token: String,
    val journalKey: String? = null,
) {
    init {
        instanceOrigin(origin)
        require(listOf(installationId, accountId, deviceId).all { Uuid.parseOrNull(it) != null })
        require(digestPattern.matches(token))
        require(journalKey == null || digestPattern.matches(journalKey))
        require(Instant.parseOrNull(expiresAt) != null)
    }

    fun expired(clock: Clock = Clock.System) = Instant.parse(expiresAt) <= clock.now()
}

@Serializable
internal class SessionReply(val accountId: String, val deviceId: String, val expiresAt: String, val token: String)

internal suspend fun ServerSites.login(email: String, password: String, label: String): NativeSession =
    exchange("login", label, mapOf("email" to email.trim(), "password" to password))

internal suspend fun ServerSites.redeem(link: NativeLink, label: String): NativeSession {
    require(link.origin.toString().trimEnd('/') == address && pairingCode.matches(link.code))
    return exchange("redeem", label, mapOf("code" to link.code))
}

private suspend fun ServerSites.exchange(path: String, label: String, values: Map<String, String>): NativeSession {
    require(session == null && label.trim().length in 1..80)
    val journalKey = newCacheKey()
    val result = mobile<SessionReply>(client.preparePost("$baseUrl/native/$path") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(values + ("label" to label.trim())))
    })
    return try {
        NativeSession(address, Uuid.random().toString(), result.accountId, result.deviceId, result.expiresAt, result.token, journalKey)
            .also { if (it.expired(clock)) throw SyncFailure(401) }
    } catch (_: IllegalArgumentException) {
        throw SyncFailure(502)
    }
}

internal suspend fun ServerSites.disconnect() {
    val current = checkNotNull(session)
    if (current.expired(clock)) return
    fetch(client.prepareDelete("$mobileUrl/session") { accept(ContentType.Application.Json) }) { response ->
        if (response.status.value !in listOf(204, 401)) throw SyncFailure(response.status.value)
    }
}

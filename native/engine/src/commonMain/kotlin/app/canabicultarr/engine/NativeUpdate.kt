package app.canabicultarr.engine

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.accept
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class NativeUpdate(val status: String, val latest: String? = null)

@Serializable
private data class Release(
    @SerialName("tag_name") val tag: String,
    val draft: Boolean,
    val prerelease: Boolean,
)

private const val RELEASE_URL = "https://api.github.com/repos/kinouzero/canabicultarr/releases/latest"
private const val MAX_RELEASE_BYTES = 512 * 1024
private val stableTag = Regex("""v?([0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9})""")
private val installedTag = Regex(
    """v?([0-9]{1,9}\.[0-9]{1,9}\.[0-9]{1,9})(-(?:alpha|beta|rc)[.-]?[0-9]*)?(?:\+[A-Za-z0-9.-]+)?""",
    RegexOption.IGNORE_CASE,
)

private fun compareRelease(installed: String, latest: String): NativeUpdate {
    val match = installedTag.matchEntire(installed)
        ?: return NativeUpdate("serverAboutUnknown", latest)
    val version = match.groupValues[1].split('.').map(String::toInt)
    val stable = latest.split('.').map(String::toInt)
    val difference = version.indices.firstOrNull { stable[it] != version[it] }
    val newer = if (difference == null) match.groupValues[2].isNotEmpty() else stable[difference] > version[difference]
    return NativeUpdate(if (newer) "serverAboutAvailable" else "serverAboutCurrent", latest)
}

/** The public request never uses a paired session or follows a release-provided URL. */
internal class StableReleases(private val clock: TimeSource = TimeSource.Monotonic) {
    private val lock = Mutex()
    private var cached: Pair<TimeMark, String>? = null

    suspend fun check(installed: String, transport: () -> HttpClientEngine): NativeUpdate = lock.withLock {
        cached?.let { (time, tag) ->
            if (time.elapsedNow() < 12.hours) return compareRelease(installed, tag)
        }
        try {
            transport().use { engine ->
                HttpClient(engine) {
                    followRedirects = false
                    install(HttpTimeout) { requestTimeoutMillis = 5_000 }
                }.use { client ->
                    client.prepareGet(RELEASE_URL) {
                        accept(ContentType.Application.Json)
                        headers.append(HttpHeaders.UserAgent, "Canabicultarr update checker")
                    }.execute { response ->
                        when (response.status.value) {
                            200 -> {
                                val bytes = response.bodyAsChannel().readBuffer(MAX_RELEASE_BYTES + 1L).readByteArray()
                                require(bytes.size <= MAX_RELEASE_BYTES)
                                val release = decoder.decodeFromString<Release>(bytes.decodeToString(throwOnInvalidSequence = true))
                                require(!release.draft && !release.prerelease)
                                val tag = requireNotNull(stableTag.matchEntire(release.tag)).groupValues[1]
                                cached = clock.markNow() to tag
                                compareRelease(installed, tag)
                            }
                            403, 429 -> NativeUpdate("serverAboutLimited")
                            404 -> NativeUpdate("serverAboutNoRelease")
                            401 -> NativeUpdate("serverAboutInaccessible")
                            else -> NativeUpdate("serverAboutUnavailable")
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            NativeUpdate("serverAboutUnavailable")
        }
    }

    private val decoder = Json { ignoreUnknownKeys = true }
}

internal val nativeReleases = StableReleases()

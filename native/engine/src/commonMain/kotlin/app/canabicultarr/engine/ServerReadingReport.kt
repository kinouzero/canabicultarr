package app.canabicultarr.engine

import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlinx.serialization.Serializable

internal val readingReports = setOf("serverTrendDay", "serverTrendWeek", "serverTrendMonth")

internal val previousPeriods = setOf("serverPreviousDay", "serverPreviousWeek", "serverPreviousMonth")
internal val channelComparisons = setOf("serverCompareDay", "serverCompareWeek", "serverCompareMonth")
internal val readingComparisons = previousPeriods + channelComparisons

private val reportTime = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{6}Z""")
private const val FILE_LIMIT = 2 * 1024 * 1024
private const val ENCODED_LIMIT = (FILE_LIMIT + 2) / 3 * 4

internal fun isReportTime(value: String) = reportTime.matches(value) && Instant.parseOrNull(value) != null

@Serializable
private class ReadingExport(val content: String)

// Only explicit exports can ask for a file. Never use a server-supplied filename or URL.
internal suspend fun ServerSites.exportReadings(request: RecordRequest.Workspace): RecordResult {
    val format = request.exportFormat
    if (request.screen !in readingReports || !isReportTime(request.reportAsOf) ||
        format !in setOf("csv", "pdf") || request.reportLocale !in setOf("en", "fr")
    ) return RecordResult(422, error = "invalidWorkspace")

    val body = mapOf(
        "screen" to request.screen, "id" to request.id, "reportAsOf" to request.reportAsOf,
        "exportFormat" to format, "locale" to request.reportLocale,
    )
    val encoded = mobile<ReadingExport>(client.preparePost("$mobileUrl/reading-exports") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(body))
    }, maxBytes = ENCODED_LIMIT + 1024L).content
    if (encoded.length !in 1..ENCODED_LIMIT) throw SyncFailure(502)
    val bytes = try {
        Base64.decode(encoded)
    } catch (_: IllegalArgumentException) {
        throw SyncFailure(502)
    }
    val prefix = if (format == "pdf") "%PDF-" else "\uFEFFmeasurement_id,sensor_id,"
    val header = prefix.encodeToByteArray()
    if (bytes.size !in header.size..FILE_LIMIT || !header.indices.all { bytes[it] == header[it] }) throw SyncFailure(502)
    val name = "Canabicultarr-" + request.screen + "-" + request.reportAsOf.take(10) + "." + format
    val file = ExportedDocument(idForRecord(), clock.now().toEpochMilliseconds(), FileCopy(name, encoded))
    return RecordResult(200, listOf(file))
}

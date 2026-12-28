package app.canabicultarr.engine

import app.cash.sqldelight.db.SqlDriver
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.io.files.Path
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Site(val id: String, val name: String)

@Serializable
data class LocalResult<T>(
    val status: Int,
    val data: List<T> = emptyList(),
    val error: String? = null,
    val hasNext: Boolean = false,
    val careItems: List<StockChoice> = emptyList(),
    val moreCareItems: Boolean = false,
    val plantCounts: PlantCounts? = null,
    val dayCounts: List<Long> = emptyList(),
    val panel: WorkspacePanel? = null,
    val folderPath: List<Folder> = emptyList(),
    val stageOptions: List<WorkspaceOption> = emptyList(),
    val careActions: List<String> = emptyList(),
    val waterLiters: String = "",
    val wateringProducts: List<LocalSupply> = emptyList(),
    val wateringWarning: String = "",
    val wateringPreferred: String = "", val wateringHint: String = "",
    val overviewPdf: OverviewPdf? = null,
    val stockSnapshot: StockSnapshot? = null,
    val strainCount: Long? = null,
)

typealias SiteResult = LocalResult<Site>

@Serializable
sealed interface SiteRequest : LocalRequest {
    @Serializable
    @SerialName("createSite")
    data class Create(val name: String) : SiteRequest

    @Serializable
    @SerialName("listSites")
    data class ListPage(val page: Int = 1, val perPage: Int = 20) : SiteRequest
}

internal val wire = Json {
    classDiscriminator = "operation"
    encodeDefaults = true
}

// Match Laravel's TrimStrings at the edges. Keep spaces inside a name intact.
internal fun String.validName(limit: Int = 120): String? {
    val name = trim {
        it.isWhitespace() || it in "\u0000\u0085\u00ad\u034f\u061c\u115f\u1160\u17b4\u17b5\u180e\u2800\u3164\ufeff\uffa0" ||
            it in '\u200b'..'\u200f' || it in '\u2060'..'\u2065' || it in '\u206a'..'\u206f'
    }
    // Laravel counts Unicode code points, Kotlin's String.length counts UTF-16 units.
    if (name.isEmpty() || name.length > limit * 2 || '\u0000' in name) return null
    var index = 0
    var count = 0
    while (index < name.length) {
        val ch = name[index++]
        if (ch.isHighSurrogate()) {
            if (index == name.length || !name[index++].isLowSurrogate()) return null
        } else if (ch.isLowSurrogate()) return null
        if (++count > limit) return null
    }
    return name
}

internal fun SiteRequest.validated(): SiteRequest? = when (this) {
    is SiteRequest.Create -> name.validName()?.let { copy(name = it) }
    is SiteRequest.ListPage -> takeIf { page > 0 && perPage in 1..100 }
}

internal fun SiteRequest.invalid() = SiteResult(
    422, error = if (this is SiteRequest.Create) "locations.validation.nameInvalid" else "locations.validation.pageInvalid"
)

internal fun localSites(
    request: SiteRequest,
    cancelled: () -> Boolean,
    directory: (() -> Path)? = null,
    open: () -> SqlDriver,
): SiteResult {
    val command = request.validated() ?: return request.invalid()
    return localCall(cancelled, open) { db, checkCancelled ->
        if (directory != null) MediaStore(directory(), db.recordsQueries).recover()
        val sites = db.siteQueries
        when (command) {
            is SiteRequest.ListPage -> {
                val size = command.perPage.toLong()
                val rows = sites.listSites(size + 1, (command.page - 1) * size, ::Site)
                    .executeAsList()
                checkCancelled()
                SiteResult(200, rows.take(command.perPage), hasNext = rows.size > command.perPage)
            }
            is SiteRequest.Create -> sites.transactionWithResult {
                val key = command.name.lowercase()
                if (sites.siteByKey(key).executeAsOneOrNull() != null) {
                    return@transactionWithResult SiteResult(409, error = "locations.errors.nameTaken")
                }
                val site = Site(Uuid.random().toString(), command.name)
                sites.insertSite(site.id, site.name, key, Clock.System.now().toString())
                // The last cancellation point is inside the transaction so it rolls back.
                checkCancelled()
                SiteResult(201, listOf(site))
            }
        }
    }
}

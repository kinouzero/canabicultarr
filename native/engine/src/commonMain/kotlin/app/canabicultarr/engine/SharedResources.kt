package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import io.ktor.util.sha256
import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable
internal class ResourcePage(
    val id: String, val kind: String, val page: Int, val more: Boolean, val entries: List<Entry>,
) {
    @Serializable
    class Entry(val id: String, val label: String, val shared: Boolean, val management: Boolean? = null)
}

@Serializable private class ResourceRequest(
    val id: String, val kind: String, val page: String = "1", val grant: String? = null, val remove: String? = null,
    val enable: String? = null, val disable: String? = null,
)
@Serializable private class FileSearch(val search: String = "")
@Serializable private class RequestedFile(val id: String)
@Serializable private class FileSelection(val ids: List<String>? = null, val ticket: String? = null)

private const val PAGE_SIZE = 12

// A local owner picks individual items. The mobile device cannot choose its own scope.
internal class SharedResources(database: ProfileDatabase, private val media: MediaStore?) {
    private val grants = database.sharingQueries
    private val records = database.recordsQueries
    val histories = SharedHistories(database, media)

    fun stock(device: String) = grants.sharedItems(device, ::StockItem).executeAsList()

    fun manage(site: String, body: JsonObject, now: Long): ResourcePage {
        val request = Json.decodeFromJsonElement<ResourceRequest>(body)
        val device = grants.grantOwner(request.id, site, now).executeAsOneOrNull() ?: missing()
        val page = request.page.toIntOrNull()?.takeIf { it > 0 } ?: invalid()
        val start = (page - 1L) * PAGE_SIZE
        if (listOfNotNull(request.grant, request.remove, request.enable, request.disable).size > 1) invalid()
        if (request.kind == "plants") {
            if (request.enable != null || request.disable != null) invalid()
            return histories.manage(device, site, page, PAGE_SIZE, request.grant, request.remove)
        }
        val files = request.kind == "files"
        if (!files && request.kind != "stock") invalid()
        val documents = if (files) grants.shareableDocuments(PAGE_SIZE + 1L, start, ::Document).executeAsList() else emptyList()
        val items = if (files) emptyList() else records.items(PAGE_SIZE + 1L, start, ::StockItem).executeAsList()
        val options = if (files) documents.map { StockChoice(it.id, it.name + " · #" + it.id.take(8)) }
            else items.map { it.choice() }
        val allowed = (if (files) library(device).map { it.id } else stock(device).map { it.id }).toMutableSet()
        val managed = grants.managedItems(device).executeAsList().toMutableSet()
        val visible = options.take(PAGE_SIZE)
        val eligible = items.take(PAGE_SIZE).filter { it.supportsStockSync() }.map { it.id }.toSet()
        val toggle = request.enable ?: request.disable
        if (toggle != null) {
            val enable = request.enable != null
            if (files || toggle !in allowed || visible.none { it.id == toggle } || (enable && toggle !in eligible)) {
                invalid("transferChanged")
            }
            if (if (enable) managed.add(toggle) else managed.remove(toggle)) {
                grants.setManagement(if (enable) 1L else 0L, device, toggle)
                grants.resourceAccessChanged(device)
            }
        }
        val change = request.grant ?: request.remove
        if (change != null) {
            if (visible.none { it.id == change }) invalid("transferChanged")
            if (request.grant != null && change !in allowed) {
                if (allowed.size >= (if (files) 30 else 100)) invalid("sharingResourceLimit")
                if (files) {
                    val document = documents.single { it.id == change }
                    val checksum = sha256(store().bytes(document)).toHexString()
                    grants.grantFile(device, change, checksum)
                } else {
                    grants.grantItem(device, change)
                    grants.resourceAccessChanged(device)
                }
                allowed.add(change)
            } else if (request.remove != null && allowed.remove(change)) {
                if (files) {
                    grants.invalidateSelectedFile(device, change)
                    grants.removeFile(device, change)
                } else {
                    grants.removeItem(device, change)
                    grants.resourceAccessChanged(device)
                }
            }
        }
        return ResourcePage(device, request.kind, page, options.size > PAGE_SIZE, visible.map {
            val management = (it.id in managed).takeIf { _ -> it.id in allowed && (it.id in eligible || it.id in managed) }
            ResourcePage.Entry(it.id, it.name, it.id in allowed, management)
        })
    }

    private fun store() = media ?: invalid("storageUnavailable")

    private fun library(device: String) = grants.grantedFiles(device).executeAsList().map {
        RemoteFile(it.id, it.name, "", it.byte_count.toInt(), 1L, it.mime_type, it.sha256)
    }

    fun search(device: String, body: JsonObject): SharingReply {
        val search = Json.decodeFromJsonElement<FileSearch>(body).search.trim()
        if (search.length > 120) invalid()
        return reply(library(device).filter { it.name.contains(search, ignoreCase = true) })
    }

    fun select(device: String, body: JsonObject, now: Long, expires: Long): SharingReply {
        val request = Json.decodeFromJsonElement<FileSelection>(body)
        val ticket = request.ticket
        if (ticket != null) {
            if (request.ids != null || !digestPattern.matches(ticket)) invalid()
            return reply(mapOf("valid" to grants.validSelection(device, digest(ticket), now).executeAsOne()))
        }
        val ids = request.ids ?: invalid()
        if (ids.size !in 1..4 || ids.distinct().size != ids.size) invalid()
        val available = library(device).associateBy { it.id }
        val files = ids.map { available[it] ?: missing() }
        val code = newCacheKey()
        val until = minOf(expires, now + 86_400_000)
        grants.markSelectedFiles(ids, device)
        grants.selectFiles(digest(code), until, device)
        return reply(Selection(files, code, Instant.fromEpochMilliseconds(until).toString()))
    }

    fun download(device: String, site: String, plants: Boolean, body: JsonObject): SharingReply {
        val id = Json.decodeFromJsonElement<RequestedFile>(body).id
        val file = library(device).firstOrNull { it.id == id }
        if (file == null) {
            if (!plants) missing()
            return reply(Base64.encode(store().bytes(histories.photo(device, site, id))))
        }
        val bytes = store().bytes(store().open(id))
        if (sha256(bytes).toHexString() != file.sha256) return SharingReply(409)
        return reply(Base64.encode(bytes))
    }
}

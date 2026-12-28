package app.canabicultarr.engine

import app.canabicultarr.db.LocationCoverLinks
import kotlin.uuid.Uuid

private fun LocationCoverLinks.preview(label: String) =
    Row(label, title ?: name, mime_type, screen = "entryFile", id = id)

internal fun WorkspaceController.locationCoverRows(kind: String): List<Row> {
    val photos = db.locationEditQueries.locationCoverLinks(kind, id, null).executeAsList()
    val cover = photos.firstOrNull() ?: return emptyList()
    return buildList {
        add(cover.preview("serverCurrentCover"))
        if (photos.size > 1) add(link("serverChooseCover", "locationCovers", "$kind:$id"))
    }
}

internal fun WorkspaceController.locationCover(): Panel {
    val picker = request.screen == "locationCovers"
    val parts = id.split(':')
    if (parts.size != (if (picker) 2 else 4) || parts.drop(1).any { Uuid.parseOrNull(it)?.toString() != it }) invalid()
    val (kind, location) = parts
    val subject = when (kind) {
        "site" -> siteName(location)
        "room" -> q.room(location).executeAsOneOrNull()?.name ?: missing()
        "zone" -> q.zone(location).executeAsOneOrNull()?.name ?: missing()
        else -> invalid("invalidLocation")
    }
    val photos = db.locationEditQueries
    val cover = photos.locationCoverLinks(kind, location, null).executeAsList().firstOrNull() ?: missing()
    if (picker) {
        if (request.save) invalid()
        val choices = photos.coverCandidates(kind, location, cover.id, term, limit, offset).executeAsList()
        return paged("serverChooseCover", subject, choices.map {
            Row(name = it.title ?: it.name, detail = it.mime_type, screen = "locationCover",
                id = "$id:${cover.id}:${it.id}")
        }, if (request.page == 1 && term.isEmpty()) listOf(cover.preview("serverCurrentCover")) else emptyList())
    }
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    if (cover.id != parts[2]) throw LocalFailure(409, "fileChanged")
    if (parts[3] == cover.id) invalid()
    val selected = photos.locationCoverLinks(kind, location, parts[3]).executeAsOneOrNull() ?: missing()
    return form("serverSetCover", listOf(Field("confirm", "guestConfirm", "toggle", "false")),
        subject, listOf(selected.preview("photo"), cover.preview("serverCurrentCover")), "serverSetCover") {
        if (it["confirm"] != "true") invalid()
        // The workspace transaction keeps both links intact and leaves new photos behind the cover.
        photos.movePhotoToEnd(cover.sequence)
        photos.setPhotoPosition(cover.sequence, selected.sequence)
    }
}

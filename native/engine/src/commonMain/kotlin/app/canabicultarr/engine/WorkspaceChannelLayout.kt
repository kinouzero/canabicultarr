package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase

internal val channelLayoutScreens = setOf("channelLayout", "editChannelTile", "resetChannelLayout")
private const val MAX_TILES = 100

internal class ChannelScope(
    val key: String, val subject: String, val site: String,
    val plant: String? = null, val room: String? = null, val zone: String? = null,
) {
    fun readings(db: ProfileDatabase, term: String, limit: Long, offset: Long, includeHidden: Boolean = false) =
        db.placeChannelsQueries.channelsAt(key, site, plant, room, zone, if (includeHidden) 1L else 0L,
            term, limit, offset).executeAsList()
}

internal fun WorkspaceController.channelScope(key: String, sharedSite: String? = null): ChannelScope {
    val target = key.substringAfter(':', "")
    if (target.isEmpty() || ':' in target) invalid()
    val scope = when (key.substringBefore(':')) {
        "plant" -> {
            val plant = plants.get(target)
            if (sharedSite != null && plant.stage == "archived") missing()
            ChannelScope(key, plant.title(), plant.siteId, plant = target)
        }
        "site" -> ChannelScope(key, siteName(target), target)
        "room", "zone" -> {
            val zone = if (key.startsWith("zone:")) q.zone(target).executeAsOneOrNull() ?: missing() else null
            val room = q.room(zone?.room_id ?: target).executeAsOneOrNull() ?: missing()
            ChannelScope(key, placeName(room.name, zone?.name), room.site_id, room = room.id, zone = zone?.id)
        }
        else -> invalid()
    }
    if (sharedSite != null && scope.site != sharedSite) missing()
    return scope
}

internal fun WorkspaceController.channelLayout(sharedSite: String? = null): Panel {
    val editing = request.screen == "editChannelTile"
    val scope = channelScope(if (editing) id.substringBeforeLast(':') else id, sharedSite)
    val tiles = db.placeChannelsQueries
    val resetLabel = if (scope.plant == null) "serverResetLocationChannels" else "serverResetPlantChannels"
    if (request.screen == "resetChannelLayout") {
        return form(resetLabel, listOf(Field("confirm", "guestConfirm", "toggle", "false")), scope.subject) {
            if (it["confirm"] != "true") invalid()
            tiles.reset(scope.key)
        }
    }

    // Rebuild the eligible set in the write transaction, including after a device is reassigned.
    val all = scope.readings(db, "", MAX_TILES + 1L, 0, includeHidden = true)
    val hidden = tiles.hidden(scope.key).executeAsList().toSet()
    if (!editing) {
        val links = buildList {
            if (tiles.customized(scope.key).executeAsOne()) add(link(resetLabel, "resetChannelLayout", scope.key))
            if (all.size > MAX_TILES) add(Row("channelLayoutLimit", warning = true))
        }
        val rows = if (all.size > MAX_TILES) emptyList() else all.mapIndexedNotNull { index, item ->
            val name = "${item.asset} · ${item.name}"
            if (term !in name.lowercase()) return@mapIndexedNotNull null
            val shown = item.id !in hidden
            Row(name = name, detail = if (shown) "#${index + 1}" else "", badge = if (shown) "" else "serverChannelHidden",
                screen = "editChannelTile", id = "${scope.key}:${item.id}")
        }
        return paged("channelLayout", scope.subject, rows.drop(offset.coerceAtMost(rows.size.toLong()).toInt()), links)
    }

    if (all.size > MAX_TILES) invalid("channelLayoutLimit")
    val item = all.singleOrNull { it.id == id.substringAfterLast(':') } ?: missing()
    val visible = all.map { it.id }.filterNot { it in hidden }
    val others = visible.filterNot { it == item.id }.toMutableList()
    val position = visible.indexOf(item.id).takeIf { it >= 0 } ?: others.size
    return form("channelLayout", listOf(
        Field("visible", "channelLayoutVisible", "toggle", (item.id !in hidden).toString()),
        Field("position", "serverTilePosition", "number", (position + 1).toString()),
    ), "${item.asset} · ${item.name}") { values ->
        if (values["visible"] == "true") {
            val rank = values.getValue("position").toIntOrNull()?.takeIf { it in 1..MAX_TILES } ?: invalid()
            others.add((rank - 1).coerceAtMost(others.size), item.id)
        }
        val ranks = others.withIndex().associate { it.value to it.index + 1L }
        tiles.reset(scope.key)
        for (channel in all) {
            checkCancelled()
            tiles.setPosition(scope.key, channel.id, ranks[channel.id] ?: 0L)
        }
    }
}

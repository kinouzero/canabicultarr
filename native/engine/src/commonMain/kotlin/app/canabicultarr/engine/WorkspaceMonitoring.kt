package app.canabicultarr.engine

import app.canabicultarr.db.AlertReading
import app.canabicultarr.db.Asset_channel
import app.canabicultarr.db.Channel_alert_state
import app.canabicultarr.db.ComparisonGroups
import app.canabicultarr.db.EpisodeHeads
import app.canabicultarr.db.HistoryData
import app.canabicultarr.db.Local_channels
import app.canabicultarr.db.Site_asset
import app.canabicultarr.db.Stats
import kotlin.math.abs
import kotlin.math.round

internal val equipmentKinds = listOf("sensor", "pump", "fan", "light", "outlet", "humidifier", "dehumidifier", "otherDevice")
internal val measurementKinds = listOf(
    "temperature", "air_humidity", "soil_moisture", "battery", "ph", "conductivity", "illuminance", "power", "customMeasurement",
)

// Keep SQLite's floating-point sum finite even at the row-count limit.
internal fun Double.validReading() = isFinite() && abs(this) <= Double.MAX_VALUE / Long.MAX_VALUE

private fun String.reading() = replace(',', '.').toDoubleOrNull()?.takeIf { it.validReading() } ?: invalid("invalidReading")
private fun Double.display() = toString().removeSuffix(".0")
private fun Double.formatReading(decimals: Int?): String {
    if (decimals == null || abs(this) >= 1e9) return display()
    val scale = readingScales[decimals]
    val rounded = round(abs(this) * scale).toLong()
    return (if (this < 0 && rounded != 0L) "-" else "") + rounded.formattedStock(decimals)
}
private val readingScales = intArrayOf(1, 10, 100, 1_000, 10_000, 100_000, 1_000_000)
private fun Double.withUnit(unit: String, decimals: Int? = null) = formatReading(decimals) + " " + unit
private fun Long.stateLabel() = if (this == 1L) "enabled" else "disabled"
private fun enabledField(flag: Long?) = Field("enabled", "enabled", "toggle", (flag != 0L).toString())
private fun Map<String, String>.flag() = if (getValue("enabled") == "true") 1L else 0L

internal fun WorkspaceController.monitoring(): Panel = when (request.screen) {
    "devices", "plantDevices" -> equipmentList()
    "device" -> equipmentDetail()
    "assetTargets", "assetTarget" -> equipmentLocation()
    "acknowledge" -> acknowledge()
    "alertEpisodes", "alertEpisode" -> alertHistory()
    "siteChannels", "roomChannels", "zoneChannels", "plantMeasurements" -> scopedMeasurements()
    in channelLayoutScreens -> channelLayout()
    "editDevice", "newDevice" -> equipmentForm()
    "channelTypes" -> channelTypePicker(asset(id).name)
    "channel", "newChannel" -> channelForm()
    "comparisons" -> comparisonGroups()
    "compare" -> compareChannels()
    "staleMeasurements" -> staleMeasurements()
    "channelAlertPolicy" -> channelAlertPolicy()
    "alerts" -> openChannelAlerts()
    "measurements", "favoriteChannels" -> {
        val subject = siteName()
        val favorites = if (request.screen == "favoriteChannels") 1L else 0L
        val readings = q.latest(id, null, favorites, term, limit, offset).executeAsList()
        val types = db.customMeasurements(readings.map { it.kind })
        paged(request.screen, subject, readings.map {
            it.summary(types[it.kind]).copy(screen = "channel", id = it.id)
        })
    }
    "readings", "readingPeriods", "readingDates", "readingReport" -> readingHistory()
    "reading" -> recordMeasurement()
    else -> invalid()
}

internal const val READING_FRESHNESS_MS = 86_400_000L

internal fun Local_channels.suggestion(type: CustomMeasurement? = null): ReadingSuggestion {
    val reading = checkNotNull(value_)
    val below = low != null && reading < low
    val action = when (type?.definition?.nature ?: kind) {
        "soil_moisture", "substrate_moisture" -> "checkMoisture"
        "battery" -> "checkBattery"
        else -> "checkReading"
    }
    return ReadingSuggestion(
        action, id, "$asset · $name", reading.withUnit(unit), checkNotNull(if (below) low else high).withUnit(unit),
        if (below) "belowThreshold" else "aboveThreshold", checkNotNull(measured_at),
    )
}

internal fun WorkspaceController.readingSuggestions(): Panel {
    val plant = if (request.screen == "plantSuggestions") plants.get(id) else null
    val subject = plant?.title() ?: siteName()
    val queries = db.suggestionsQueries
    val since = now - READING_FRESHNESS_MS
    val channels = if (plant != null) queries.plantSuggestions(id, since, now, term, limit, offset)
        else queries.suggestions(id, since, now, term, limit, offset)
    val readings = channels.executeAsList()
    val types = db.customMeasurements(readings.map { it.kind })
    return paged("readingSuggestions", subject, readings.map { channel ->
        val suggestion = channel.suggestion(types[channel.kind])
        val comparison = if (suggestion.direction == "belowThreshold") "<" else ">"
        Row(suggestion.action, suggestion.channel, "${suggestion.value} $comparison ${suggestion.threshold}",
            suggestion.measuredAt, suggestion.direction, "channel", suggestion.channelId, warning = true)
    })
}

private fun WorkspaceController.scopedMeasurements(): Panel {
    val kind = if (request.screen == "plantMeasurements") "plant" else request.screen.removeSuffix("Channels")
    val scope = channelScope("$kind:$id")
    val plant = scope.plant != null
    val channels = scope.readings(db, term, limit, offset)
    val types = db.customMeasurements(channels.map { it.kind })
    val links = buildList {
        val allHidden = request.page == 1 && channels.isEmpty() && term.isEmpty() &&
            scope.readings(db, "", 1, 0, includeHidden = true).isNotEmpty()
        if (request.page == 1 && (channels.isNotEmpty() || allHidden)) {
            add(link("channelLayout", "channelLayout", scope.key))
            if (!plant) add(Row("placeChannelsHint"))
            if (allHidden) add(Row(if (plant) "serverNoVisibleChannels" else "serverNoVisibleTiles"))
        }
    }
    return paged(if (plant) "measurements" else "placeChannels", scope.subject, channels.map {
        it.summary(types[it.kind], if (plant) null else now - READING_FRESHNESS_MS)
            .copy(screen = if (plant) "channel" else "readings", id = it.id)
    }, links)
}

internal fun WorkspaceController.comparisonGroups(shared: Boolean = false): Panel {
    val subject = siteName()
    val groups = if (shared) db.guestEquipmentQueries.sharedGroups(id, limit, offset, ::ComparisonGroups).executeAsList()
        else db.comparisonQueries.comparisonGroups(id, limit, offset).executeAsList()
    val types = db.customMeasurements(groups.map { it.kind })
    return paged("comparisons", subject, groups.map {
        Row(it.kind, it.unit, it.total.toString(), badge = "channels", screen = "compare", id = it.anchor)
            .withCustomType(types[it.kind])
    }, search = false)
}

private fun WorkspaceController.compareChannels(): Panel {
    val reference = q.currentChannel(id).executeAsOneOrNull() ?: missing()
    val query = db.comparisonQueries
    val peers = query.peers(reference.site_id, reference.kind, reference.unit, term, limit, offset).executeAsList()
    val visible = peers.take(RECORD_PAGE_SIZE.toInt()).map { it.id }
    val series = if (visible.isEmpty()) emptyMap() else query.recentSamples(visible).executeAsList()
        .groupBy({ it.channel }, { it.sample })
    val custom = db.customMeasurements(listOf(reference.kind))[reference.kind]
    val rows = peers.map { channel ->
        val summary = channel.summary(custom, now - READING_FRESHNESS_MS)
        val values = series[channel.id].orEmpty()
        val detail = if (values.size < 2) summary.detail
            else "${values.sparkline()}  ${values.first().formatReading(custom?.definition?.decimals)} → ${summary.detail}"
        summary.copy(detail = detail, screen = "readings", id = channel.id)
    }
    val hint = if (series.values.any { it.size > 1 }) listOf(Row("comparisonTrend")) else emptyList()
    return paged("comparisons", siteName(reference.site_id) + " · " + reference.unit, rows, hint)
}

private fun WorkspaceController.staleMeasurements(): Panel {
    val subject = siteName()
    val cutoff = now - READING_FRESHNESS_MS
    val rows = db.comparisonQueries.staleChannels(id, cutoff, term, limit, offset).executeAsList()
    val types = db.customMeasurements(rows.map { it.kind })
    return paged("staleMeasurements", subject, rows.map {
        it.summary(types[it.kind], cutoff).copy(screen = "channel", id = it.id)
    })
}

private fun List<Double>.sparkline(): String {
    val min = min()
    val span = max() - min
    return buildString {
        for (sample in this@sparkline) {
            val index = if (span == 0.0) 3 else ((sample - min) * 7 / span).toInt().coerceIn(0, 7)
            append("▁▂▃▄▅▆▇█"[index])
        }
    }
}

private fun WorkspaceController.equipmentList(): Panel {
    val plant = if (request.screen == "plantDevices") plants.get(id) else null
    val site = plant?.siteId ?: id
    val subject = plant?.title() ?: siteName(site)
    val links = buildList {
        add(link("addDevice", "newDevice", id))
        if (plant == null) {
            add(link("assignEquipment", "assignSite", id))
            add(link("enableEquipment", "enableEquipment", id))
            add(link("disableEquipment", "disableEquipment", id))
        } else if (plant.stage != "archived") add(link("assignEquipment", "assignPlant", id))
        if (plant != null) add(link("devices", "devices", site))
    }
    return paged("devices", subject, q.assets(site, plant?.id, term, limit, offset).executeAsList().map {
        val location = it.plant_name ?: it.room?.let { room -> placeName(room, it.zone) }
        Row(it.kind, it.name, location.orEmpty(), badge = it.enabled.stateLabel(), screen = "device", id = it.id)
    }, links)
}

private fun WorkspaceController.asset(key: String) = q.asset(key).executeAsOneOrNull() ?: missing()
private fun WorkspaceController.channel() = q.channel(id).executeAsOneOrNull() ?: missing()

private fun WorkspaceController.equipmentDetail(): Panel {
    val asset = asset(id)
    val links = buildList {
        add(Row("edit", badge = asset.enabled.stateLabel(), screen = "editDevice", id = id))
        if (asset.plant_id == null) {
            val location = q.assetPlace(id).executeAsOneOrNull()
            add(Row("devicePlace", detail = location?.let { placeName(it.room, it.zone) } ?: siteName(asset.site_id),
                screen = "assetTargets", id = id))
        }
        if (deviceSchedules && asset.kind != "sensor") add(link("scheduleWindow", "window", id))
        val pagedTypes = q.presets("measureTypes", "", 1, 100).executeAsOneOrNull() != null
        add(link("addChannel", if (pagedTypes) "channelTypes" else "newChannel", id))
        asset.plant_id?.let { add(Row("plantLabel", plants.get(it).title(), screen = "plant", id = it)) }
    }
    val channels = q.channels(id, term, limit, offset).executeAsList()
    val types = db.customMeasurements(channels.map { it.kind })
    return paged("channels", asset.name, channels.map {
        Row(it.kind, it.name, it.unit, badge = it.enabled.stateLabel(), screen = "channel", id = it.id)
            .withCustomType(types[it.kind])
    }, links)
}

private fun WorkspaceController.equipmentLocation(): Panel {
    val device = asset(id.substringBefore(':'))
    if (device.plant_id != null) invalid("invalidLocation")
    return chooseLocation(device.site_id, "devicePlace", device.name, "assetTargets", "assetTarget",
        q.assetPlace(device.id).executeAsOneOrNull() != null, "siteOnly", "devicePlace", "devicePlaceHint") { room, zone ->
        q.removePlace(device.id)
        if (room != null) q.assignPlace(device.id, room, zone)
    }
}

private fun WorkspaceController.equipmentForm(): Panel {
    val asset = if (request.screen == "editDevice") asset(id) else null
    val plant = if (asset == null && q.siteName(id).executeAsOneOrNull() == null) plants.get(id)
        else asset?.plant_id?.let(plants::get)
    val site = asset?.site_id ?: plant?.siteId ?: id
    val available = q.plantChoices(site).executeAsList()
    val options = buildList {
        if (plant != null) add(Option(plant.id, name = plant.title()))
        for (row in available.take(100)) {
            if (row.id != plant?.id) add(Option(row.id, name = row.coalesce + " #" + row.id.take(8)))
        }
    }
    val fields = listOf(
        nameField(asset?.name.orEmpty()),
        choice("kind", "deviceKind", labels(*equipmentKinds.toTypedArray()), asset?.kind ?: "sensor", true),
        choice("plant", "plantLabel", options, plant?.id),
        enabledField(asset?.enabled),
    )
    val rows = if (available.size > 100) listOf(Row("devicePlantLimit")) else emptyList()
    return form(if (asset == null) "addDevice" else "edit", fields, asset?.name ?: siteName(site), rows) { values ->
        val name = values.getValue("name").label()
        val kind = values.getValue("kind")
        val assigned = values.getValue("plant").ifEmpty { null }
        if (assigned != null && plants.get(assigned).siteId != site) invalid()
        if (asset == null) q.insertAsset(idForRecord(), site, assigned, name, kind, values.flag())
        else {
            if (kind == "sensor" && q.windowForAsset(id).executeAsOneOrNull() != null) {
                invalid(if (deviceSchedules) "windowInUse" else "deviceKindDesktop")
            }
            if (assigned != null) q.removePlace(asset.id)
            q.updateAsset(assigned, name, kind, values.flag(), asset.id)
        }
    }
}

private fun Row.withCustomType(type: CustomMeasurement?) =
    if (type == null) this else copy(label = "", name = name + " · " + type.name)

private fun Local_channels.summary(customType: CustomMeasurement?, staleBefore: Long? = null): Row {
    val reading = value_
    val status = when {
        reading == null -> "waitingForValue"
        staleBefore != null && measured_at != null && measured_at < staleBefore -> "staleReading"
        low != null && reading < low -> "belowThreshold"
        high != null && reading > high -> "aboveThreshold"
        else -> "latestReading"
    }
    return Row(if (customType == null) kind else "", listOfNotNull(asset, name, customType?.name).joinToString(" · "),
        reading?.withUnit(unit, customType?.definition?.decimals).orEmpty(), measured_at, status,
        warning = status == "belowThreshold" || status == "aboveThreshold" || status == "staleReading")
}

internal val alertSeverities = listOf(
    Option("info", "serverInfo"), Option("warning", "serverWarning"), Option("critical", "serverCritical"),
)

private fun WorkspaceController.channelAlertPolicy(): Panel {
    if (request.page != 1 || term.isNotEmpty()) invalid()
    val channel = channel()
    val policies = db.channelAlertsQueries
    val policy = policies.policy(id).executeAsOneOrNull()
    val fields = listOf(
        enabledField(policy?.enabled),
        choice("severity", "serverSeverity", alertSeverities, policy?.severity ?: "warning", true),
        Field("missingMinutes", "channelMissingMinutes", "number", policy?.missing_minutes?.toString().orEmpty()),
    )
    return form("serverRules", fields, channel.subject(asset(channel.asset_id)), listOf(Row("channelAlertHint"))) { values ->
        val delay = values.getValue("missingMinutes").takeIf { it.isNotEmpty() }?.let {
            it.toLongOrNull()?.takeIf { minutes -> minutes in 1..525_600 } ?: invalid("invalidMissingMinutes")
        }
        // An edit to severity must not restart the wait for the first reading.
        val start = if (policy?.enabled == 1L && policy.missing_minutes != null) policy.started_at else now
        policies.setPolicy(id, values.flag(), values.getValue("severity"), delay, start)
    }
}

internal fun Channel_alert_state.asChannel() = Local_channels(
    id, site_id, plant_id, asset, name, kind, unit, low, high, favorite_rank, measured_at, value_, quality,
)

private fun WorkspaceController.openChannelAlerts(): Panel {
    val subject = siteName()
    val active = db.channelAlertsQueries.openAlerts(id, now, term, limit, offset).executeAsList()
    val types = db.customMeasurements(active.map { it.kind })
    return paged("alerts", subject, active.map { alert ->
        val row = alert.asChannel().summary(types[alert.kind])
        val severity = alertSeverities.first { it.value == alert.severity }.label
        val missing = alert.missing_at?.takeIf { it <= now }
        row.copy(
            label = severity, screen = "channel", id = alert.id, warning = true,
            badge = if (missing != null) "serverReadingsMissing" else row.badge,
            detail = if (missing != null) "" else row.detail, at = missing ?: row.at,
        )
    })
}

private fun WorkspaceController.channelForm(): Panel {
    val channel = if (request.screen == "channel") channel() else null
    val asset = asset(channel?.asset_id ?: id.substringBefore(':'))
    val selected = if (channel == null && ':' in id) id.substringAfter(':') else null
    val fields = buildList {
        add(nameField(channel?.name.orEmpty()))
        // Editing the unit or type would change the meaning of historical readings.
        if (channel == null) {
            add(choice("kind", "measurementKind", channelKinds(selected), selected ?: "temperature", true))
            add(Field("unit", "unit"))
        }
        add(Field("low", "thresholdLow", "number", channel?.low?.display().orEmpty()))
        add(Field("high", "thresholdHigh", "number", channel?.high?.display().orEmpty()))
        add(Field("rank", "channelFavoriteRank", "number", channel?.favorite_rank?.toString().orEmpty()))
        add(enabledField(channel?.enabled))
    }
    val rows = buildList {
        if (channel == null) {
            add(Row("measurementUnitHint"))
        } else {
            val type = db.customMeasurements(listOf(channel.kind))[channel.kind]
            val current = q.currentChannel(channel.id).executeAsOneOrNull()
            if (current != null) {
                val summary = current.summary(type)
                add(summary)
                if (summary.warning) {
                    q.alertReading(id).executeAsOneOrNull()?.let { alert ->
                        if (alert.acknowledged_at != null) add(Row("acknowledged", at = alert.acknowledged_at))
                        else add(link("acknowledge", "acknowledge", "$id:${alert.id}"))
                    }
                }
                add(link("addReading", "reading", channel.id))
                if (db.comparisonQueries.hasPeer(asset.site_id, channel.kind, channel.unit, channel.id).executeAsOne()) {
                    add(link("comparisons", "compare", channel.id))
                }
            } else add(Row(channel.kind, channel.unit, badge = "disabled").withCustomType(type))
            val policy = db.channelAlertsQueries.policy(id).executeAsOneOrNull()
            if (policy?.enabled == 1L && policy.missing_minutes != null) {
                db.channelAlertsQueries.missingSince(id, now).executeAsOneOrNull()?.let {
                    add(Row("serverReadingsMissing", at = it.missing_at, warning = true))
                }
            }
            add(link("serverRules", "channelAlertPolicy", id).copy(badge = if (policy?.enabled == 0L) "disabled" else ""))
            if (channel.low != null || channel.high != null) add(link("alertEpisodes", "alertEpisodes", channel.id))
            add(link("readingHistory", "readings", channel.id))
        }
    }
    return form(if (channel == null) "addChannel" else "channelSettings", fields, asset.name, rows) { values ->
        val name = values.getValue("name").label()
        val low = values.getValue("low").takeIf(String::isNotEmpty)?.reading()
        val high = values.getValue("high").takeIf(String::isNotEmpty)?.reading()
        if (low != null && high != null && low >= high) invalid("invalidThresholds")
        val rank = values.getValue("rank").takeIf { it.isNotEmpty() }?.let { raw ->
            raw.toLongOrNull()?.takeIf { it in 1..9999 } ?: invalid("invalidFavoriteRank")
        }
        if (channel == null) {
            val kind = values.getValue("kind")
            q.insertChannel(idForRecord(), asset.id, name, kind, channelUnit(kind, values.getValue("unit")),
                low, high, values.flag(), rank)
        } else q.editChannel(name, low, high, values.flag(), rank, id)
    }
}

private fun WorkspaceController.acknowledge(): Panel {
    val channel = id.substringBefore(':')
    val alert = q.alertReading(channel).executeAsOneOrNull() ?: invalid("alertChanged")
    if (alert.id != id.substringAfter(':') || alert.acknowledged_at != null) invalid("alertChanged")
    val current = q.currentChannel(channel).executeAsOne()
    return form("acknowledge", emptyList(), current.asset,
        listOf(current.summary(db.customMeasurements(listOf(current.kind))[current.kind]), Row("acknowledgeHint")),
        action = "acknowledge") { q.acknowledge(alert.id, now) }
}

private fun Asset_channel.subject(asset: Site_asset) = "${asset.name} · $name ($unit)"

private fun WorkspaceController.recordMeasurement(): Panel {
    val channel = channel()
    val asset = asset(channel.asset_id)
    if (asset.enabled == 0L || channel.enabled == 0L) invalid("channelDisabled")
    val fields = listOf(Field("value", "readingValue", "number", required = true))
    return form("addReading", fields, channel.subject(asset)) { values ->
        val reading = values.getValue("value").reading()
        if (q.readingExists(id, now, "manual").executeAsOne()) invalid("readingDuplicate")
        q.recordReading(idForRecord(), id, asset.plant_id, now, now, reading, "manual", "good")
    }
}

internal class ReadingScope(val channel: Asset_channel, val device: Site_asset, val period: ReportPeriod?) {
    val from = period?.start ?: 0L
    val until = period?.end ?: Long.MAX_VALUE
    val subject = channel.subject(device)
}

internal fun WorkspaceController.readingScope(): ReadingScope {
    val key = if (request.screen == "readingReport") id.substringBefore(':') else id
    val channel = q.channel(key).executeAsOneOrNull() ?: missing()
    val period = if (request.screen == "readingReport") reportPeriod(id.substringAfter(':', "")) else null
    return ReadingScope(channel, asset(channel.asset_id), period)
}

internal fun Stats.readingValues(decimals: Int? = null): List<Pair<String, String>> = buildList {
    add("measurements" to count.toString())
    min?.let { add("minimum" to it.formatReading(decimals)) }
    avg?.let {
        val rounded = if (decimals == null && abs(it) in 0.001..1e12) round(it * 1000) / 1000 else it
        add("average" to rounded.formatReading(decimals))
    }
    max?.let { add("maximum" to it.formatReading(decimals)) }
}

private fun WorkspaceController.readingHistory(): Panel {
    val scope = readingScope()
    val channel = scope.channel
    val key = channel.id
    val subject = scope.subject
    when (request.screen) {
        "readingPeriods" -> return periodMenu("readingHistory", subject, "readingReport", "readingDates", key)
        "readingDates" -> return datePicker("viewReadings", "readingReport", subject) { "$key:$it" }
    }
    val period = scope.period
    val readings = q.historyData(key, scope.from, scope.until, limit, offset).executeAsList()
    val decimals = db.customMeasurements(listOf(channel.kind))[channel.kind]?.definition?.decimals
    val summary = buildList {
        if (request.page == 1 && (readings.isNotEmpty() || period != null)) {
            add(link("choosePeriod", "readingPeriods", key))
            val stats = q.stats(key, scope.from, scope.until).executeAsOne()
            for ((label, value) in stats.readingValues(decimals)) {
                add(Row(label, if (label == "measurements") value else "$value ${channel.unit}"))
            }
            if (readings.size > 1) {
                val series = readings.take(RECORD_PAGE_SIZE.toInt()).asReversed().map { it.value_ }
                add(Row("readingTrend", series.sparkline(), series.first().formatReading(decimals) + " → " + series.last().withUnit(channel.unit, decimals)))
            }
        }
    }
    val heading = listOf(subject, period?.caption.orEmpty()).filter(String::isNotEmpty).joinToString(" · ")
    return paged(period?.title ?: "readingHistory", heading, readings.map { it.row(channel.unit, decimals) }, summary, search = false)
}

private fun HistoryData.row(unit: String, decimals: Int?) = Row(
    name = value_.withUnit(unit, decimals), detail = (plant_id ?: former_plant_id)?.let { "#" + it.take(8) }.orEmpty(),
    at = measured_at, badge = if (acknowledged_at == null) "" else "acknowledged",
    screen = if (plant_id == null) "" else "plant", id = plant_id.orEmpty(),
)

private fun EpisodeHeads.summary(channel: Asset_channel, current: AlertReading?): Row {
    val status = when {
        current?.id != id -> "alertPast"
        current.acknowledged_at != null -> "acknowledged"
        else -> "alertOpen"
    }
    val below = channel.low?.let { sample < it } == true
    val comparison = if (below) "<" else ">"
    val threshold = checkNotNull(if (below) channel.low else channel.high).withUnit(channel.unit)
    return Row(if (below) "belowThreshold" else "aboveThreshold", plant_id?.let { "#" + it.take(8) }.orEmpty(),
        "${sample.display()} $comparison $threshold", measured_at, status, warning = status == "alertOpen")
}

internal fun WorkspaceController.alertHistory(currentOnly: Boolean = false): Panel {
    val restrictAssignment = if (currentOnly) 1L else 0L
    val channel = q.channel(id.substringBefore(':')).executeAsOneOrNull() ?: missing()
    val key = channel.id
    val subject = channel.subject(asset(channel.asset_id))
    val current = q.alertReading(key).executeAsOneOrNull()
    val episodes = db.alertEpisodesQueries
    if (request.screen == "alertEpisodes") {
        val heads = if (channel.low == null && channel.high == null) emptyList()
            else episodes.episodeHeads(key, 0, Long.MAX_VALUE, restrictAssignment, limit, offset).executeAsList()
        val hint = if (heads.isEmpty()) "noAlertEpisodes" else "alertEpisodeHint"
        return paged("alertEpisodes", subject, heads.map {
            it.summary(channel, current).copy(screen = "alertEpisode", id = "$key:${it.measured_at}")
        }, listOf(Row(hint)), search = false)
    }

    // Revalidate the selected episode after threshold edits or new readings.
    val at = id.substringAfter(':', "").toLongOrNull() ?: invalid()
    val head = episodes.episodeHeads(key, at, at, restrictAssignment, 1, 0).executeAsOneOrNull() ?: invalid("alertChanged")
    val since = episodes.beforeEpisode(head.id).executeAsOneOrNull()?.plus(1) ?: 0L
    val readings = q.historyData(key, since, at, limit, offset).executeAsList()
    val summary = buildList {
        val status = head.summary(channel, current)
        add(status)
        val sameAssignment = head.ending_plant == head.plant_id && head.ending_former == null
        if (head.id != current?.id && (!currentOnly || sameAssignment)) {
            head.ended_at?.let { add(Row("alertEnded", at = it)) }
        }
        if (status.warning) add(link("acknowledge", "acknowledge", "$key:${head.id}"))
        if (request.page == 1) add(Row("measurements", q.stats(key, since, at).executeAsOne().count.toString()))
    }
    val decimals = db.customMeasurements(listOf(channel.kind))[channel.kind]?.definition?.decimals
    return paged("alertEpisode", subject, readings.map { it.row(channel.unit, decimals) }, summary, search = false)
}

package app.canabicultarr.engine

private val overviewSections = listOf(
    "locationReport", "stageDeadlines", "harvestReport", "activeStrains", "stageReport", "journal",
    "activityReport", "locations", "measurements", "readingSuggestions", "alerts",
)
private val defaultLayout = overviewSections.joinToString(",")

// A hidden section keeps its position so that showing it again does not change the order.
internal fun validOverviewLayout(value: String): Boolean {
    if (value.length !in defaultLayout.length..defaultLayout.length + overviewSections.size) return false
    val keys = value.split(',').map { it.removePrefix("-") }
    return keys.size == overviewSections.size && keys.toSet() == overviewSections.toSet()
}

internal fun WorkspaceController.overview(): Panel {
    val site = db.siteQueries.siteOverview(id).executeAsOneOrNull() ?: missing()
    val layout = site.overview_layout ?: defaultLayout
    if (request.screen == "overviewLayout") {
        val sections = Field("sections", "overviewLayout", "sections", layout, overviewSections.map { Option(it, it) })
        return form("overviewLayout", listOf(sections), site.name) { values ->
            val selected = values.getValue("sections")
            if (!validOverviewLayout(selected)) invalid()
            db.siteQueries.setOverviewLayout(selected.takeUnless { it == defaultLayout }, id)
        }
    }

    // Only query visible reports. Three of them share the same stage counts.
    val stages by lazy { siteStageBreakdown() }
    val rows = buildList {
        for (key in layout.split(',')) {
            if (key.startsWith('-')) continue
            add(when (key) {
                "locationReport" -> Row(key, screen = key, id = id, locationCounts = stages.counts)
                "stageDeadlines" -> deadlineOverview()
                "harvestReport" -> harvestOverview()
                "activeStrains" -> activeStrainOverview(stages.counts.active)
                "stageReport" -> Row(key, screen = key, id = id, stageDistribution = stages.activeSlices)
                "journal" -> {
                    val activity = q.siteActivity(id).executeAsOne()
                    Row(key, activity.count.toString(), at = activity.max, screen = "journalPeriods", id = id)
                }
                "activityReport" -> link(key, "sitePeriods", id)
                "locations", "measurements", "readingSuggestions", "alerts" -> link(key, key, id)
                else -> continue
            })
        }
        if (isEmpty()) add(Row("overviewEmpty"))
        add(link("overviewLayout", "overviewLayout", id))
    }
    return Panel("siteOverview", site.name, rows, canExport = rows.any { it.screen.isNotEmpty() && it.screen != "overviewLayout" })
}

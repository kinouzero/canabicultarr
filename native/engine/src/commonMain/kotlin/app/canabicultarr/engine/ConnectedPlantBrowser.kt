package app.canabicultarr.engine

class ConnectedPlantPage(
    val items: List<PhotoTarget>, val counts: PlantCounts, val page: Int, val pages: Int, val total: Int,
    val scheduleCounts: Map<String, Int>, val hasCalendar: Boolean, val dayCounts: List<Long>,
)

/** Only the visible catalog returned by the connected profile is searchable. */
fun connectedPlantPage(
    plants: List<PhotoTarget>, search: String, filter: String, sort: String, page: Int,
    dayStarts: List<Long> = emptyList(), selectedDay: Int? = null,
    strainId: String? = null, locationId: String? = null,
): ConnectedPlantPage {
    val term = search.trim().removePrefix("#").trim()
    val scoped = if (strainId == null && locationId == null) plants else plants.filter { plant ->
        (strainId == null || plant.strainId == strainId) && (locationId == null || plant.locationId == locationId)
    }
    val matching = scoped.filter { plant ->
        term.isEmpty() || plant.label.contains(term, ignoreCase = true) || plant.id.contains(term, ignoreCase = true) ||
            plant.facts.any { fact ->
                (fact.label == "strain" || fact.label == "plantLocation") && fact.value?.contains(term, ignoreCase = true) == true
            }
    }
    fun count(category: String) = matching.count { it.category == category }.toLong()
    val due = matching.count { it.isStageDue }
    val schedule = if (scoped.any { it.scheduleGroup != null || it.wateringDue }) linkedMapOf(
        "filterStageDue" to due,
        "connectedWeek" to matching.count { it.scheduleGroup == "connectedWeek" },
        "connectedLater" to matching.count { it.scheduleGroup == "connectedLater" },
        "connectedWatering" to matching.count { it.wateringDue },
    ) else emptyMap()
    val counts = PlantCounts(matching.size.toLong(), count("active"), count("planned"),
        due.toLong(), count("maturation"), 0)
    val filtered = when (filter) {
        "all" -> matching
        "due" -> matching.filter { it.isStageDue }
        "week" -> matching.filter { it.scheduleGroup == "connectedWeek" }
        "later" -> matching.filter { it.scheduleGroup == "connectedLater" }
        "watering" -> matching.filter { it.wateringDue }
        else -> matching.filter { it.category == filter }
    }
    val hasCalendar = scoped.any { it.stageDueAt != null && it.scheduleGroup != null }
    val calendar = hasCalendar && filter != "watering" && dayStarts.isNotEmpty()
    // A time zone can skip a whole date, giving two successive days the same start.
    if (calendar) require(dayStarts.size in 2..43 && dayStarts.zipWithNext().all { (a, b) -> a <= b })
    val dayCounts = MutableList(if (calendar) dayStarts.lastIndex else 0) { 0L }
    val rows = if (!calendar) filtered else {
        filtered.filter { plant ->
            val dueAt = plant.stageDueAt ?: return@filter false
            if (plant.scheduleGroup == null) return@filter false
            val index = dayStarts.indexOfLast { it <= dueAt }
            if (index !in dayCounts.indices) return@filter false
            dayCounts[index]++
            selectedDay == null || selectedDay == index
        }
    }
    val byName = Comparator<PhotoTarget> { a, b -> a.label.compareTo(b.label, ignoreCase = true) }.thenBy { it.id }
    val order = if (sort == "due") compareBy<PhotoTarget> { it.stageDueAt ?: Long.MAX_VALUE }.then(byName) else byName
    val size = RECORD_PAGE_SIZE.toInt()
    val pages = maxOf(1, (rows.size + size - 1) / size)
    val current = page.coerceIn(1, pages)
    val start = (current - 1) * size
    val items = rows.sortedWith(order).subList(start, minOf(start + size, rows.size))
    return ConnectedPlantPage(items, counts, current, pages, rows.size, schedule, hasCalendar, dayCounts)
}

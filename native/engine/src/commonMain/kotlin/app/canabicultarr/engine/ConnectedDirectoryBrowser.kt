package app.canabicultarr.engine

class ConnectedDirectoryPage(
    val items: List<DirectoryEntry>, val counts: Map<String, Int>, val page: Int, val pages: Int, val total: Int,
)

val DirectoryEntry.reference: String
    get() = facts.firstOrNull { it.label == "catalogReference" }?.value ?: "#" + id.take(8)

val DirectoryEntry.plantCount: Int
    get() = facts.firstOrNull { it.label == "catalogPlants" || it.label == "catalogDirectPlants" }
        ?.value?.toIntOrNull() ?: 0

private val locationFilters = listOf("journalSite", "catalogRoom", "catalogZone")
private val strainFilters = listOf(
    "trait_indica", "trait_sativa", "trait_hybrid", "trait_triploid", "trait_f1",
    "trait_feminized", "trait_regular", "trait_auto",
)

/** Counts describe the search before applying the selected filter. Traits can overlap. */
fun connectedDirectoryPage(
    entries: List<DirectoryEntry>, locations: Boolean, search: String, filter: String, byCount: Boolean, page: Int,
): ConnectedDirectoryPage {
    val term = search.trim().removePrefix("#").trim()
    val filters = if (locations) locationFilters else strainFilters
    val counts = (listOf("filterAll", "catalogWithPlants", "catalogNoPlants") + filters).associateWithTo(linkedMapOf()) { 0 }
    val rows = entries.filter { entry ->
        if (term.isNotEmpty() && !entry.name.contains(term, ignoreCase = true) && !entry.id.contains(term, ignoreCase = true) &&
            entry.facts.none { (it.label == "catalogReference" || it.label == "catalogParents") &&
                it.value?.contains(term, ignoreCase = true) == true }
        ) return@filter false

        val occupancy = if (entry.plantCount > 0) "catalogWithPlants" else "catalogNoPlants"
        val terms = entry.facts.firstOrNull { it.label == if (locations) "catalogKind" else "plantTraits" }?.terms.orEmpty()
        counts["filterAll"] = counts.getValue("filterAll") + 1
        counts[occupancy] = counts.getValue(occupancy) + 1
        for (termKey in terms) if (termKey in filters) counts[termKey] = counts.getValue(termKey) + 1
        filter == "filterAll" || filter == occupancy || filter in terms
    }
    val byName = Comparator<DirectoryEntry> { a, b -> a.name.compareTo(b.name, ignoreCase = true) }.thenBy { it.id }
    val order = if (byCount) compareByDescending<DirectoryEntry> { it.plantCount }.then(byName) else byName
    val size = RECORD_PAGE_SIZE.toInt()
    val pages = maxOf(1, (rows.size + size - 1) / size)
    val current = page.coerceIn(1, pages)
    val start = (current - 1) * size
    val items = rows.sortedWith(order).subList(start, minOf(start + size, rows.size))
    return ConnectedDirectoryPage(items, counts, current, pages, rows.size)
}

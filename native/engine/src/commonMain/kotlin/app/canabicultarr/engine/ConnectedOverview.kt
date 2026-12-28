package app.canabicultarr.engine

import kotlinx.serialization.Serializable

@Serializable
class ConnectedOverview(
    val summary: List<PlantFact>,
    val priorities: List<PlantPriority>,
    val remaining: Int,
)

@Serializable
class PlantPriority(val id: String, val label: String, val reason: PlantFact)

// Build this after validating the grant and applying queued care. Never persist derived deadlines.
internal fun Collection<PhotoTarget>.overview(): ConnectedOverview? {
    if (isEmpty()) return null
    val plants = this
    val summary = buildList {
        add(PlantFact("catalogPlants", plants.size.toString()))
        addAll(plants.breakdown())
        val stages = plants.mapNotNull { plant ->
            val stage = plant.facts.firstOrNull { it.label == "currentStage" } ?: return@mapNotNull null
            stage.value to stage.terms.firstOrNull { it != "plantMother" }
        }.groupingBy { it }.eachCount()
        for ((stage, count) in stages.entries.sortedByDescending { it.value }) {
            val (custom, standard) = stage
            add(PlantFact("currentStage", listOfNotNull(custom, count.toString()).joinToString(" · "), listOfNotNull(standard)))
        }
    }
    val ordered = filter { it.isStageDue || it.wateringDue || it.scheduleGroup == "connectedWeek" }
        .sortedWith(compareBy<PhotoTarget> { when {
            it.isStageDue -> 0
            it.wateringDue -> 1
            else -> 2
        } }.thenBy { it.stageDueAt ?: Long.MAX_VALUE }.thenBy { it.label }.thenBy { it.id })
    val priorities = ordered.take(10).map { plant ->
        val reason = if (plant.wateringDue && !plant.isStageDue) {
            val plan = plant.facts.firstOrNull { it.label == "plannedWatering" }
            PlantFact("connectedWatering", terms = plan?.terms.orEmpty())
        } else {
            val action = plant.facts.firstOrNull { it.label == "nextStageAction" }
            PlantFact(checkNotNull(plant.scheduleGroup), action?.value, buildList {
                addAll(action?.terms.orEmpty())
                if (plant.wateringDue) add("connectedWatering")
            }, plant.stageDueAt)
        }
        PlantPriority(plant.id, plant.label, reason)
    }
    return ConnectedOverview(summary, priorities, ordered.size - priorities.size)
}

private fun Collection<PhotoTarget>.breakdown(): List<PlantFact> {
    val facts = mutableListOf<PlantFact>()
    fun total(label: String, count: Int) {
        if (count > 0) facts.add(PlantFact(label, count.toString()))
    }
    total("filterActive", count { it.category == "active" })
    total("planned", count { it.category == "planned" })
    total("maturation", count { it.category == "maturation" })
    total("filterStageDue", count { it.isStageDue })
    total("connectedWeek", count { it.scheduleGroup == "connectedWeek" })
    total("connectedWatering", count { it.wateringDue })
    total("pending", sumOf { it.pendingCount })
    total("pendingPaused", sumOf { it.pausedCount })
    return facts
}

internal fun List<DirectoryEntry>.withTotals(
    plants: Collection<PhotoTarget>, key: (PhotoTarget) -> String?,
): List<DirectoryEntry> {
    if (isEmpty()) return this
    val groups = plants.groupBy(key)
    return map { entry ->
        val group = groups[entry.id].orEmpty()
        // Older snapshots stored pre-filter totals. Derive them from current visibility instead.
        val facts = entry.facts.filterNot { it.label == "catalogPlants" || it.label == "catalogDirectPlants" }
        val countKey = if (facts.any { it.label == "catalogKind" }) "catalogDirectPlants" else "catalogPlants"
        DirectoryEntry(entry.id, entry.name, facts + PlantFact(countKey, group.size.toString()) + group.breakdown())
    }
}

package app.canabicultarr.engine

import kotlinx.serialization.Serializable

/** Values are user text. Only the engine supplies translation keys. */
@Serializable
class PlantFact(
    val label: String, val value: String? = null,
    val terms: List<String> = emptyList(), val time: Long? = null,
)

@Serializable
internal class RecentActivity(val kind: String, val at: Long)

@Serializable
internal class ScheduledTransition(
    val id: String, val name: String? = null, val target: String, val targetName: String? = null,
    val requiresHarvestWeight: Boolean = false,
) {
    fun appendTo(facts: MutableList<PlantFact>, phase: String) {
        if (!actionId.matches(id) || !stageId.matches(target) || target == phase ||
            name?.validName(80) != name || targetName?.validName(80) != targetName
        ) throw SyncFailure(502)

        val actionKey = if (id in transitions) "plantEvent_$id" else "stageTransition"
        facts.add(PlantFact("nextStageAction", name, if (name == null) listOf(actionKey) else emptyList()))
        val standard = targetName == null && target in PlantSummary.stages
        facts.add(PlantFact("nextStageTarget", if (standard) null else targetName ?: target, buildList {
            if (standard) add(target)
            if (requiresHarvestWeight) add("stageWeightRequired")
        }))
    }

    companion object {
        private val actionId = Regex("[a-z][a-z0-9_]{0,31}")
        private val stageId = Regex("[a-z][a-z0-9_]{0,23}")
    }
}

@Serializable
internal class PlantSummary(
    val classification: String? = null, val triploid: Boolean = false, val f1: Boolean = false,
    val seedType: String? = null, val mother: Boolean = false,
    val startedAt: Long? = null, val dueAt: Long? = null,
    val recent: List<RecentActivity> = emptyList(), val nextAction: ScheduledTransition? = null,
    // A desktop stage deadline can have a label without any predefined transition.
    val stageReminder: String? = null,
) {
    fun facts(
        id: String, name: String, strain: String, location: List<String>, phase: String, phaseName: String?,
        nextWithProducts: Boolean? = null,
    ): List<PlantFact> = buildList {
        if (name.validName(256) == null || strain.validName() == null || phase.validName() == null ||
            phaseName?.validName() != phaseName || location.any { it.validName(240) == null } ||
            recent.size > 3 || recent.any { it.kind.validName() == null } ||
            (stageReminder != null && (stageReminder.validName() != stageReminder || nextAction != null)) ||
            (listOfNotNull(startedAt, dueAt) + recent.map { it.at }).any { it !in 0..253402300799999L }
        ) throw SyncFailure(502)

        val reference = "#" + id.take(8)
        val hasReference = name.endsWith(reference) || name.endsWith("#" + id.takeLast(8))
        add(PlantFact("photoTarget", if (hasReference) name else "$name · $reference"))
        if (location.isNotEmpty()) add(PlantFact("plantLocation", location.joinToString(" › ")))
        add(PlantFact("strain", strain))
        addTraits(classification, triploid, f1, seedType)
        val standard = phaseName == null && phase in stages
        add(PlantFact("currentStage", if (standard) null else phaseName ?: phase, buildList {
            if (standard) add(phase)
            if (mother) add("plantMother")
        }))
        startedAt?.let { add(PlantFact("stageSince", time = it)) }
        dueAt?.let { add(PlantFact("stageDue", time = it)) }
        if (dueAt != null && !mother && phase != "planned" && phase != "archived") {
            nextAction?.appendTo(this, phase)
            stageReminder?.let { add(PlantFact("nextStageAction", it)) }
        }
        if (nextWithProducts != null) {
            add(PlantFact("plannedWatering", terms = listOf(
                if (nextWithProducts) "plantWithFertilizer" else "plantWithoutFertilizer",
            )))
        }
        for (event in recent) {
            val key = activityKey(event.kind)
            add(PlantFact(key, time = event.at))
        }
    }

    companion object {
        val stages = setOf("planned", "sowing", "germination", "cutting", "growth", "flowering",
            "hanging_drying", "rack_drying", "curing", "maturation", "archived")
        internal fun activityKey(kind: String) = if (kind in actions) "plantEvent_$kind" else "plantActivity"
        private val actions = transitions + setOf("imported", "created", "updated", "watered", "maintained", "commented")
    }
}

private val transitions = setOf("sow", "plant", "repot_growth", "repot_flowering", "start_growth",
    "harvest", "transfer_to_rack", "transfer_to_containers", "start_maturation", "archive")
private val genetics = setOf("indica", "sativa", "hybrid")
private val seeds = setOf("feminized", "regular", "auto")

internal fun MutableList<PlantFact>.addTraits(classification: String?, triploid: Boolean, f1: Boolean, seedType: String?) {
    val traits = buildList {
        if (classification in genetics) add("trait_$classification")
        if (triploid) add("trait_triploid")
        if (f1) add("trait_f1")
        if (seedType in seeds) add("trait_$seedType")
    }
    if (traits.isNotEmpty()) add(PlantFact("plantTraits", terms = traits))
}

package app.canabicultarr.engine

import app.canabicultarr.db.records.Entries

internal fun LocalCare.activity(note: String) = kind to note.removePrefix("$title · ")

internal fun PlantAction.activity(note: String?): Pair<String, String> {
    val key = if (kind == "watered" && withFertilizer != null) {
        if (withFertilizer) "wateringWithFertilizer" else "wateringPlain"
    } else PlantSummary.activityKey(kind)
    val details = listOfNotNull(name, maintenance, liters?.let { "$it L" }, weightGrams?.let { "$it g" }, note)
    return key to details.filter(String::isNotBlank).distinct().joinToString(" · ")
}

internal fun Entries.journalRecord(checkedPath: (String, Long) -> String?): JournalEntry =
    localEntry(id, plant_id, note, document_id, occurred_at, created_at, server_action, local_care).withJournalSummary(
        fileCount = file_count,
        preview = if (document_id != null && byte_count != null) checkedPath(document_id, byte_count) else null,
        revised = revision != null, pot = pot_event != null, substrate = used_substrate,
    )

internal fun JournalEntry.withJournalSummary(
    fileCount: Long, preview: String? = null, revised: Boolean = false, pot: Boolean = false, substrate: Boolean = false,
): JournalEntry {
    val (key, text) = when {
        care != null -> care.activity(note)
        action != null -> action.activity(note)
        substrate -> "journalRepot" to note
        pot -> "serverTypeContainer" to note
        else -> "plantEvent_commented" to note
    }
    return copy(
        photoPath = preview, journalTitleKey = key, journalIcon = activityIcon(key),
        journalText = text.takeUnless { it == note }, corrected = revised, attachmentCount = fileCount,
    )
}

private fun activityIcon(key: String) = when (key) {
    "wateringPlain", "wateringWithFertilizer", "plantEvent_watered" -> "water"
    "maintenance", "plantEvent_maintained" -> "scissors"
    "journalRepot", "serverTypeContainer", "plantEvent_repot_growth", "plantEvent_repot_flowering" -> "pot"
    "plantEvent_sow" -> "seed"
    "plantEvent_created", "plantEvent_plant" -> "sprout"
    "plantEvent_updated" -> "edit"
    "plantEvent_start_growth" -> "leaf"
    "plantEvent_harvest" -> "harvest"
    "plantEvent_transfer_to_rack" -> "rack"
    "plantEvent_transfer_to_containers" -> "jar"
    "plantEvent_start_maturation" -> "hourglass"
    "plantEvent_archive" -> "archive"
    else -> "journal"
}

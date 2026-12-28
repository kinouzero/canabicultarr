package app.canabicultarr.engine

import kotlinx.serialization.json.Json

// Source-prefixed IDs cannot accidentally address an editable reminder.
internal fun historicalActivity(
    source: String, id: String, plant: String, at: Long, created: Long, plantName: String?,
    strain: String, site: String, note: String?, serverAction: String?, localCare: String?,
    stage: String?, reminder: String?, weight: String?, actionName: String?, stageName: String?,
): ScheduledReminder {
    val (key, detail) = when {
        stage != null -> {
            val builtin = stage in PlantSummary.stages
            val details = listOfNotNull(if (builtin) null else stageName ?: stage, actionName, weight?.let { "$it g" })
            (if (builtin) stage else "currentStage") to details.joinToString(" · ")
        }
        reminder != null -> "agendaCompleted" to reminder
        localCare != null -> Json.decodeFromString<LocalCare>(localCare).activity(note.orEmpty())
        serverAction != null -> Json.decodeFromString<PlantAction>(serverAction).activity(note)
        else -> "plantEvent_commented" to note.orEmpty()
    }
    return ScheduledReminder("$source:$id", plant, detail, at, created, plantName, strain, site, activityKey = key)
}

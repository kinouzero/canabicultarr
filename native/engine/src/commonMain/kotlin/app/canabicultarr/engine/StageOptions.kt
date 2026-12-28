package app.canabicultarr.engine

import app.canabicultarr.db.Stage_rule

// Persist the same identifiers as the web catalog. Clients only render the symbol.
internal val stageSymbols = mapOf(
    "seed" to "🌰", "sprout" to "🌱", "leaf" to "🌿", "flower" to "🌸", "pot" to "🪴",
    "scissors" to "✂️", "harvest" to "🧺", "hanger" to "👕", "rack" to "🗄️", "jar" to "🫙",
    "hourglass" to "⏳", "archive" to "📦", "clock" to "🕒", "water" to "💧", "humidity" to "💦",
    "light" to "💡", "fan" to "🌀", "pump" to "🚰", "sensor" to "📡", "box" to "🗃️",
    "camera" to "📷", "journal" to "📓", "message" to "💬", "bell" to "🔔", "refresh" to "🔄", "arrow" to "➡️",
)

private val defaultIcons = mapOf(
    "planned" to "clock", "sowing" to "seed", "germination" to "sprout", "cutting" to "sprout",
    "growth" to "leaf", "flowering" to "flower", "hanging_drying" to "hanger", "rack_drying" to "rack",
    "curing" to "jar", "maturation" to "hourglass", "archived" to "archive",
)

internal fun stageIconKey(stage: String, rule: Stage_rule?) = rule?.icon ?: defaultIcons[stage] ?: "clock"

internal fun stageCare(stage: String, rule: Stage_rule?): List<String> {
    if (!canConfigureWatering(stage)) return emptyList()
    val enabled = stage == "germination" || stage == "growth" || stage == "flowering"
    return buildList {
        if (rule?.watering?.let { it == 1L } ?: enabled) {
            add("wateringPlain")
            add("wateringWithFertilizer")
        }
        if (rule?.maintenance?.let { it == 1L } ?: enabled) add("maintenance")
    }
}

internal fun Map<String, String>.careFlag(key: String) = if (get(key) == "true") 1L else 0L

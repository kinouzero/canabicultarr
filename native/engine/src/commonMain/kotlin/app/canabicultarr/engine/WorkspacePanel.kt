package app.canabicultarr.engine

import kotlinx.serialization.Serializable

@Serializable
data class WorkspacePanel(
    val title: String, val subject: String = "", val rows: List<WorkspaceRow> = emptyList(),
    val fields: List<WorkspaceField> = emptyList(), val action: String = "", val searchable: Boolean = false,
    val canExport: Boolean = false,
    val stageNames: Map<String, String> = emptyMap(),
    val stageIcons: Map<String, String> = emptyMap(),
    val webPath: String = "", val reportAsOf: String = "",
)

@Serializable
data class WorkspaceRow(
    val label: String = "", val name: String = "", val detail: String = "", val at: Long? = null,
    val badge: String = "", val screen: String = "", val id: String = "", val warning: Boolean = false,
    val harvestCount: Long? = null, val locationCounts: PlantCounts? = null,
    val deadlineCounts: DeadlineCounts? = null,
    val activeStrainCount: Long? = null, val strainShare: StrainShare? = null,
    val stageDistribution: List<StageSlice>? = null, val stageShare: StrainShare? = null,
    val dailyActivity: ActivityDay? = null,
    val stockComparison: StockComparison? = null, val thumbnail: String? = null,
    val readingTrend: List<Double?>? = null, val card: WorkspaceCard? = null,
)

@Serializable
data class WorkspaceCard(
    val traits: List<String>, val links: List<CardLink>,
    val strain: String? = null, val location: String? = null, val stageName: String? = null,
    val since: Long? = null, val due: Long? = null, val day: Int? = null,
    val wateringDue: Boolean? = null, val lastWatering: Long? = null,
    val plantCount: Int? = null, val roomCount: Int? = null, val zoneCount: Int? = null,
    val seedStock: String? = null, val yield: String? = null, val thc: String? = null, val cbd: String? = null,
)

@Serializable
data class CardLink(val screen: String, val id: String)

@Serializable
data class StockComparison(val balance: String, val withdrawnBar: Double, val balanceBar: Double)

@Serializable
data class ActivityDay(
    val day: String, val waterings: Long, val maintenance: Long, val transitions: Long, val peak: Long,
)

@Serializable
data class StageSlice(val stage: String, val count: Long)

@Serializable
data class StrainShare(val active: Long, val total: Long)

@Serializable
data class DeadlineCounts(val overdue: Long, val upcoming: Long)

@Serializable
data class WorkspaceField(
    val key: String, val label: String, val kind: String = "text", val value: String = "",
    val options: List<WorkspaceOption> = emptyList(), val required: Boolean = false, val subject: String = "",
)

@Serializable
data class WorkspaceOption(val value: String, val label: String = "", val name: String = "", val icon: String = "")

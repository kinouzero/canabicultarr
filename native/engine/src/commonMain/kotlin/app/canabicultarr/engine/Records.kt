package app.canabicultarr.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface LocalRequest

@Serializable
data class PlantLocation(val room: String? = null, val zone: String? = null)

@Serializable
data class EntryFile(val name: String, val size: Int)

interface LocalGalleryRequest {
    val plantId: String?
    val strainId: String?
    val locationType: String?
    val locationId: String?
}

@Serializable
sealed interface RecordRequest : LocalRequest {
    @Serializable @SerialName("workspace")
    data class Workspace(
        val screen: String, val id: String = "", val page: Int = 1, val search: String = "",
        val save: Boolean = false, val values: Map<String, String> = emptyMap(),
        val plantIds: List<String> = emptyList(),
        val firstDay: String = "", val dayStarts: List<Long> = emptyList(),
        val exportFormat: String = "", val reportAsOf: String = "", val reportLocale: String = "",
    ) : RecordRequest

    @Serializable @SerialName("createPlant")
    data class CreatePlant(
        val siteId: String, val strain: String, val name: String? = null,
        val room: String? = null, val zone: String? = null, val quantity: Int = 1,
    ) : RecordRequest

    @Serializable @SerialName("updatePlant")
    data class UpdatePlant(
        val plantId: String, val name: String? = null, val room: String? = null, val zone: String? = null,
    ) : RecordRequest

    @Serializable @SerialName("batchPlants")
    data class BatchPlants(
        val siteId: String, val plantIds: List<String>, val kind: String,
        val room: String? = null, val zone: String? = null, val stage: String? = null,
        val dueAt: Long? = null, val label: String? = null,
    ) : RecordRequest

    @Serializable @SerialName("getPlant")
    data class GetPlant(val plantId: String) : RecordRequest

    @Serializable @SerialName("listPlants")
    data class Plants(
        val siteId: String, val page: Int = 1, val search: String = "",
        val filter: String = "all", val sort: String = "recent",
        val groupByLocation: Boolean = false,
        val gallery: Boolean = false, val location: PlantLocation? = null,
        val includeCovers: Boolean = false, val strainId: String? = null,
    ) : RecordRequest

    @Serializable @SerialName("listStrains")
    data class Strains(
        val page: Int = 1, val search: String = "", val includeCovers: Boolean = false, val sort: String = "name",
    ) : RecordRequest

    @Serializable @SerialName("getStrain")
    data class GetStrain(val id: String) : RecordRequest

    @Serializable @SerialName("batchStrains")
    data class BatchStrains(val versions: Map<String, Long>, val changes: StrainTraitChanges) : RecordRequest

    @Serializable @SerialName("saveStrain")
    data class SaveStrain(
        val name: String, val traits: StrainTraits = StrainTraits(), val id: String? = null, val version: Long = 0,
    ) : RecordRequest

    @Serializable @SerialName("recordStage")
    data class RecordStage(
        val plantId: String, val stage: String, val startedAt: Long? = null,
        val dueAt: Long? = null, val reminderLabel: String? = null, val harvestWeightGrams: String? = null,
    ) : RecordRequest

    @Serializable @SerialName("listStages")
    data class Stages(val plantId: String, val page: Int = 1) : RecordRequest

    @Serializable @SerialName("addEntry")
    data class AddEntry(
        val plantId: String, val note: String, val occurredAt: Long? = null, val care: LocalCare? = null,
        val files: List<EntryFile> = emptyList(),
    ) : RecordRequest

    @Serializable @SerialName("listEntries")
    data class Entries(val plantId: String, val page: Int = 1) : RecordRequest

    @Serializable @SerialName("addReminder")
    data class AddReminder(val plantId: String, val label: String, val dueAt: Long) : RecordRequest

    @Serializable @SerialName("listReminders")
    data class Reminders(val plantId: String, val page: Int = 1) : RecordRequest

    @Serializable @SerialName("listAgenda")
    data class Agenda(
        val from: Long? = null, val until: Long? = null, val page: Int = 1,
        val dayStarts: List<Long> = emptyList(), val history: Boolean = false, val siteId: String? = null,
        val notificationsOnly: Boolean = false,
    ) : RecordRequest

    @Serializable @SerialName("updateReminder")
    data class UpdateReminder(val id: String, val label: String, val dueAt: Long) : RecordRequest

    @Serializable @SerialName("completeReminder")
    data class CompleteReminder(val id: String) : RecordRequest

    @Serializable @SerialName("addDocument")
    data class AddDocument(val name: String, val folderId: String? = null) : RecordRequest

    @Serializable @SerialName("browseFolder")
    data class BrowseFolder(
        val folderId: String? = null, val page: Int = 1, val search: String = "", val foldersOnly: Boolean = false,
        val archived: Boolean = false, val format: String = "", val sort: String = "newest",
    ) : RecordRequest

    @Serializable @SerialName("saveFolder")
    data class SaveFolder(
        val name: String, val parentId: String? = null, val id: String? = null, val version: Long? = null,
    ) : RecordRequest

    @Serializable @SerialName("deleteFolder")
    data class DeleteFolder(val id: String, val version: Long) : RecordRequest

    @Serializable @SerialName("moveDocument")
    data class MoveDocument(
        val id: String, val folderId: String? = null, val fromFolderId: String? = null,
    ) : RecordRequest

    @Serializable @SerialName("moveDocuments")
    data class MoveDocuments(
        val ids: List<String>, val fromFolderId: String? = null, val folderId: String? = null, val archived: Boolean = false,
    ) : RecordRequest

    @Serializable @SerialName("setDocumentsArchived")
    data class SetDocumentsArchived(
        val ids: List<String>, val folderId: String? = null, val archived: Boolean,
    ) : RecordRequest

    @Serializable @SerialName("updateDocumentInfo")
    data class UpdateDocumentInfo(
        val id: String, val title: String, val description: String? = null, val metadataVersion: Long,
        val folderId: String? = null, val archived: Boolean = false,
    ) : RecordRequest

    @Serializable @SerialName("documentVersions")
    data class DocumentVersions(val id: String, val page: Int = 1) : RecordRequest

    @Serializable @SerialName("replaceDocument")
    data class ReplaceDocument(val id: String, val name: String, val folderId: String? = null) : RecordRequest

    @Serializable @SerialName("deleteDocument")
    data class DeleteDocument(val id: String, val folderId: String? = null) : RecordRequest

    @Serializable @SerialName("addPhoto")
    data class AddPhoto(
        val name: String, override val plantId: String? = null, override val strainId: String? = null,
        override val locationType: String? = null, override val locationId: String? = null,
    ) : RecordRequest, LocalGalleryRequest

    @Serializable @SerialName("photoLibrary")
    data class PhotoLibrary(
        val page: Int = 1, val search: String = "",
        override val plantId: String? = null, override val strainId: String? = null,
        override val locationType: String? = null, override val locationId: String? = null,
    ) : RecordRequest, LocalGalleryRequest

    @Serializable @SerialName("attachPhoto")
    data class AttachPhoto(
        override val plantId: String? = null, val documentId: String, override val strainId: String? = null,
        override val locationType: String? = null, override val locationId: String? = null,
    ) : RecordRequest, LocalGalleryRequest

    @Serializable @SerialName("listDocuments")
    data class Documents(
        val page: Int = 1, override val plantId: String? = null, val photosOnly: Boolean = false,
        override val strainId: String? = null, override val locationType: String? = null,
        override val locationId: String? = null,
    ) : RecordRequest, LocalGalleryRequest

    @Serializable @SerialName("exportReport")
    data class ExportReport(
        val screen: String, val id: String = "", val search: String = "",
        val firstDay: String = "", val dayStarts: List<Long> = emptyList(), val format: String = "",
    ) : RecordRequest

    @Serializable @SerialName("exportDocument")
    data class ExportDocument(val id: String) : RecordRequest

    @Serializable @SerialName("openDocument")
    data class OpenDocument(val id: String) : RecordRequest

    @Serializable @SerialName("createItem")
    data class CreateItem(val name: String, val unit: String, val decimals: Int = 0) : RecordRequest

    @Serializable @SerialName("listItems")
    data class Items(val page: Int = 1, val search: String = "", val lowOnly: Boolean = false) : RecordRequest

    @Serializable @SerialName("getItem")
    data class GetItem(val itemId: String) : RecordRequest

    @Serializable @SerialName("recordMovement")
    data class RecordMovement(val itemId: String, val kind: String, val quantity: String) : RecordRequest

    @Serializable @SerialName("moveStock")
    data class MoveStock(val itemId: String, val delta: Long) : RecordRequest

    @Serializable @SerialName("listMovements")
    data class Movements(val itemId: String, val page: Int = 1) : RecordRequest
}

@Serializable
sealed interface LocalRecord {
    val id: String
    val createdAt: Long
}

@Serializable @SerialName("strain")
data class Strain(
    override val id: String, val name: String, override val createdAt: Long,
    val version: Long = 1, val traits: StrainTraits = StrainTraits(), val coverPath: String? = null,
) : LocalRecord

@Serializable @SerialName("plant")
data class Plant(
    override val id: String, val siteId: String, val strainId: String, val strain: String,
    val name: String?, override val createdAt: Long, val stage: String,
    val room: String? = null, val zone: String? = null, val stageStartedAt: Long? = null,
    val nextReminder: String? = null, val nextDueAt: Long? = null,
    val traits: StrainTraits = StrainTraits(), val nextReminderStage: String? = null,
    val readingSuggestion: ReadingSuggestion? = null,
    val stageName: String? = null, val nextReminderStageName: String? = null,
    val stageIcon: String = "", val careActions: List<String> = emptyList(),
    val wateringHint: String = "",
    val locationTotal: Long? = null,
    val coverPath: String? = null, val stageDueAt: Long? = null, val lastWatering: Long? = null,
    val currentPot: String? = null, val canManagePot: Boolean = false,
    val sownAt: Long? = null, val cuttingTakenAt: Long? = null, val harvestWeightGrams: String? = null,
    val stageIndefinite: Boolean = false, val sameReminderAsStage: Boolean = false,
) : LocalRecord

@Serializable
data class ReadingSuggestion(
    val action: String, val channelId: String, val channel: String, val value: String,
    val threshold: String, val direction: String, val measuredAt: Long,
)

@Serializable
data class PlantCounts(
    val total: Long, val active: Long, val planned: Long, val due: Long,
    val maturation: Long, val archived: Long,
)

@Serializable @SerialName("stage")
data class Stage(
    override val id: String, val plantId: String, val stage: String, val startedAt: Long,
    override val createdAt: Long, val stageDueAt: Long? = null, val actionName: String? = null,
    val harvestWeightGrams: String? = null,
    val stageName: String? = null, val stageIcon: String = "",
) : LocalRecord

@Serializable @SerialName("entry")
data class JournalEntry(
    override val id: String, val plantId: String, val note: String, val documentId: String?,
    val occurredAt: Long, override val createdAt: Long,
    val photoPath: String? = null, val action: PlantAction? = null, val care: LocalCare? = null,
    val journalTitleKey: String = "plantEvent_commented", val journalIcon: String = "journal",
    val journalText: String? = null, val attachmentCount: Long = 0, val corrected: Boolean = false,
) : LocalRecord

@Serializable @SerialName("reminder")
data class Reminder(
    override val id: String, val plantId: String, val label: String, val dueAt: Long,
    override val createdAt: Long, val reminderStage: String? = null, val reminderStageName: String? = null,
) : LocalRecord

@Serializable @SerialName("scheduledReminder")
data class ScheduledReminder(
    override val id: String, val plantId: String, val label: String, val dueAt: Long,
    override val createdAt: Long, val plantName: String?, val strain: String, val siteName: String,
    val reminderStage: String? = null, val activityKey: String? = null, val reminderStageName: String? = null,
) : LocalRecord

@Serializable @SerialName("folder")
data class Folder(
    override val id: String, val name: String, val parentId: String?, val version: Long, override val createdAt: Long,
) : LocalRecord

@Serializable @SerialName("document")
data class Document(
    override val id: String, val name: String, val mimeType: String, val byteCount: Long,
    override val createdAt: Long, val path: String? = null, val version: Long = 1,
    val title: String? = null, val description: String? = null, val metadataVersion: Long = 0,
) : LocalRecord

@Serializable @SerialName("exportedDocument")
data class ExportedDocument(
    override val id: String, override val createdAt: Long, val file: FileCopy,
) : LocalRecord

@Serializable @SerialName("item")
data class StockItem(
    override val id: String, val name: String, val unit: String, val decimals: Long,
    val balance: Long, override val createdAt: Long,
    val kind: String? = null, val minimum: Long? = null, val place: String? = null,
) : LocalRecord

// The ledger is append-only. A changed count invalidates offsets, even for backdated entries.
@Serializable
data class StockSnapshot(val item: StockItem, val movementCount: Long)

@Serializable @SerialName("movement")
data class Movement(
    override val id: String, val itemId: String, val delta: Long, override val createdAt: Long,
) : LocalRecord

typealias RecordResult = LocalResult<LocalRecord>

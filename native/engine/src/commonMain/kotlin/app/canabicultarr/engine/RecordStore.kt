package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.io.files.Path

internal class LocalFailure(val status: Int, val code: String) : Exception()
internal fun invalid(code: String = "invalidRequest"): Nothing = throw LocalFailure(422, code)
internal fun missing(): Nothing = throw LocalFailure(404, "notFound")

internal fun <T> localCall(
    cancelled: () -> Boolean,
    open: () -> SqlDriver,
    body: (ProfileDatabase, () -> Unit) -> LocalResult<T>,
): LocalResult<T> {
    fun checkCancelled() {
        if (cancelled()) throw CancellationException()
    }

    return try {
        checkCancelled()
        val driver = open()
        try {
            val database = ProfileDatabase(driver)
            checkCancelled()
            body(database, ::checkCancelled)
        } finally {
            driver.close()
        }
    } catch (error: LocalFailure) {
        LocalResult(error.status, error = error.code)
    } catch (_: CancellationException) {
        LocalResult(499, error = "cancelled")
    } catch (_: Exception) {
        LocalResult(500, error = "storageUnavailable")
    }
}

internal const val RECORD_PAGE_SIZE = 20L
private fun newId() = Uuid.random().toString()
internal fun String.label(limit: Int = 120) = validName(limit) ?: invalid("invalidName")
private fun created(row: LocalRecord) = RecordResult(201, listOf(row))

internal class RecordStore(
    private val db: ProfileDatabase,
    directory: Path?,
    private val now: Long,
    private val managedItems: Set<String>? = if (directory == null) emptySet() else null,
    private val checkCancelled: () -> Unit,
) {
    constructor(db: ProfileDatabase, directory: Path?, checkCancelled: () -> Unit) :
        this(db, directory, Clock.System.now().toEpochMilliseconds(), checkCancelled = checkCancelled)

    private val queries = db.recordsQueries
    private val plants = PlantBrowser(db, checkCancelled)
    // A delegated workspace can record care, but has no file system capability.
    private val media by lazy { MediaStore(directory ?: throw LocalFailure(403, "accessDenied"), queries) }
    private val versions by lazy { FileVersions(db, media) }
    private val explorer by lazy { FileExplorer(db.foldersQueries, media) }

    fun execute(
        request: RecordRequest, attachment: ByteArray? = null, deviceSchedules: Boolean = false,
    ): RecordResult {
        media.recover()
        if (attachment != null && request !is AddEntry) {
            val type = attachment.mediaType()
            val name = when (request) {
                is AddPhoto -> {
                    if (!type.startsWith("image/")) invalid("invalidMedia")
                    checkGallery(request)
                    request.name.fileLabel(160) ?: invalid("invalidName")
                }
                is AddDocument -> request.name.fileLabel(160) ?: invalid("invalidName")
                is ReplaceDocument -> request.name.fileLabel(160) ?: invalid("invalidName")
                else -> invalid()
            }
            val document = Document(newId(), name, type, attachment.size.toLong(), now)
            return media.save(listOf(PendingDocument(document, attachment)), checkCancelled) {
                if (request is AddDocument && request.folderId != null) explorer.place(document.id, request.folderId)
                if (request is AddPhoto) linkPhoto(request, document.id)
                if (request is ReplaceDocument) created(versions.replace(request, document)) else created(document)
            }
        }

        return when (request) {
            is Workspace -> write {
                val snapshot = if (request.screen == "stockMovements") stockSnapshot(request.id) else null
                WorkspaceController(db, request, now, plants, this, checkCancelled, deviceSchedules).execute(snapshot)
            }
            is Plants -> db.transactionWithResult {
                StageCatalog(db, now).describe(plants.list(request, now), picker = true,
                    cardMedia = if (request.includeCovers) media else null)
            }
            is GetPlant -> db.transactionWithResult { StageCatalog(db, now).describe(plants.detail(request.plantId, now), picker = true) }
            is BatchPlants -> write { batch(request) }
            is UpdatePlant -> write { StageCatalog(db, now).describe(plants.update(request, now)) }
            is Strains -> db.transactionWithResult {
                if (request.search.length > 240 || '\u0000' in request.search) invalid()
                val term = request.search.trim().removePrefix("#").lowercase()
                if (request.sort !in setOf("name", "recent", "oldest")) invalid()
                val rows = page(request.page) { size, start ->
                    queries.strains(term, request.sort, size, start, ::localStrain)
                }.copy(strainCount = queries.strainCount(term).executeAsOne())
                if (!request.includeCovers || rows.data.isEmpty()) return@transactionWithResult rows
                val photos = db.dashboardQueries.strainCovers(rows.data.map { it.id }, ::CardPhoto).executeAsList()
                val covers = media.coverPaths(photos)
                rows.copy(data = rows.data.map { (it as Strain).copy(coverPath = covers[it.id]) })
            }
            is GetStrain -> RecordResult(200, listOf(db.localStrainById(request.id)))
            is SaveStrain -> write { db.saveStrain(request, now) }
            is BatchStrains -> write { db.batchStrains(request, checkCancelled) }
            is Stages -> db.transactionWithResult {
                val rows = page(request.page) { size, start -> queries.stagesWithDeadlines(request.plantId, size, start, ::Stage) }
                StageCatalog(db, now).describe(rows, picker = true)
            }
            is Entries -> db.transactionWithResult {
                val entries = page(request.page, { row -> row.journalRecord(media::checkedPath) }) { size, start ->
                    queries.entries(request.plantId, size, start)
                }
                db.journalOptions(request.plantId, entries, now)
            }
            is Reminders -> db.transactionWithResult {
                StageCatalog(db, now).describe(page(request.page) { size, start -> queries.reminders(request.plantId, size, start, ::Reminder) })
            }
            is Agenda -> db.transactionWithResult {
                if (request.notificationsOnly && (request.history || request.dayStarts.isNotEmpty())) invalid()
                val from = request.from ?: 0L
                val until = request.until ?: MAX_TIME + 1
                if (from !in 0..MAX_TIME || until <= from || until > MAX_TIME + 1) invalid()
                val site = request.siteId
                if (site != null && !db.siteQueries.siteExists(site).executeAsOne()) missing()
                val counts = calendarCounts(request.dayStarts, request.history, site)
                val rows = page(request.page) { size, start ->
                    if (request.history) {
                        val first = maxOf(from, request.dayStarts.firstOrNull() ?: from)
                        val end = minOf(until, request.dayStarts.lastOrNull() ?: until)
                        db.activityQueries.history(first, end, site, size, start, ::historicalActivity)
                    } else queries.agenda(from, until, site, if (request.notificationsOnly) 1L else 0L,
                        size, start, ::ScheduledReminder)
                }
                StageCatalog(db, now).describe(rows.copy(dayCounts = counts))
            }
            is BrowseFolder -> db.transactionWithResult { explorer.browse(request).also { checkCancelled() } }
            is UpdateDocumentInfo -> write { versions.updateInfo(request) }
            is DocumentVersions -> db.transactionWithResult { versions.history(request).also { checkCancelled() } }
            is DeleteDocument -> write { versions.delete(request) }.also { media.recover() }
            is SaveFolder -> write { explorer.save(request, now) }
            is DeleteFolder -> write { explorer.delete(request) }
            is MoveDocument -> write { explorer.move(listOf(request.id), request.fromFolderId, request.folderId) }
            is MoveDocuments -> write { explorer.move(request.ids, request.fromFolderId, request.folderId, request.archived) }
            is SetDocumentsArchived -> write { explorer.setArchived(request) }
            is Documents -> page(request.page, { it.record(if (request.photosOnly) media else null) }) { size, start ->
                val photos = if (request.photosOnly) 1L else 0L
                checkGallery(request)
                when {
                    request.locationId != null -> queries.locationDocuments(
                        checkNotNull(request.locationType), request.locationId, size, start)
                    request.strainId != null -> queries.strainDocuments(request.strainId, size, start)
                    request.plantId != null -> queries.plantDocuments(request.plantId, photos, size, start)
                    else -> queries.documents(photos, size, start)
                }
            }
            is PhotoLibrary -> {
                checkGallery(request)
                if (request.search.length > 240 || '\u0000' in request.search) invalid()
                val term = request.search.trim().removePrefix("#").trimStart().lowercase()
                page(request.page, { it.record(media) }) { size, start ->
                    queries.photoLibrary(
                        term = term, plant = request.plantId, strain = request.strainId,
                        location = request.locationId, kind = request.locationType.orEmpty(),
                        now = now, count = size, start = start,
                    )
                }
            }
            is AttachPhoto -> write {
                checkGallery(request)
                val document = media.open(request.documentId)
                if (!document.mimeType.startsWith("image/")) invalid("invalidMedia")
                if (queries.sharedPhoto(document.id, now).executeAsOne()) throw LocalFailure(409, "photoShared")
                val linked = when {
                    request.plantId != null -> queries.hasPlantPhoto(request.plantId, document.id)
                    request.strainId != null -> queries.hasStrainPhoto(request.strainId, document.id)
                    else -> queries.hasLocationPhoto(checkNotNull(request.locationType),
                        checkNotNull(request.locationId), document.id)
                }.executeAsOne()
                if (!linked) {
                    if (db.fileVersionsQueries.isHistorical(document.id).executeAsOne()) throw LocalFailure(409, "fileChanged")
                    if (db.foldersQueries.isArchived(document.id).executeAsOne()) throw LocalFailure(409, "fileArchived")
                    media.bytes(document)
                    linkPhoto(request, document.id)
                }
                RecordResult(200, listOf(document))
            }
            is ExportReport -> db.transactionWithResult {
                val query = Workspace(request.screen, request.id, search = request.search,
                    firstDay = request.firstDay, dayStarts = request.dayStarts)
                WorkspaceController(db, query, now, plants, this@RecordStore, checkCancelled).exportReport(request.format)
            }
            is ExportDocument -> {
                val doc = media.open(request.id)
                val file = fileCopy(doc.id, doc.mimeType, media.bytes(doc))
                RecordResult(200, listOf(ExportedDocument(doc.id, doc.createdAt, file)))
            }
            is Items -> {
                if (request.search.length > 240 || '\u0000' in request.search) invalid()
                val term = request.search.trim().lowercase()
                page(request.page) { size, start ->
                    if (request.lowOnly) db.stockLedgerQueries.lowItems(term, size, start, ::StockItem)
                    else db.workspaceQueries.items(term, size, start, ::StockItem)
                }
            }
            is GetItem -> RecordResult(200, listOf(itemSummary(request.itemId) ?: missing()))
            is Movements -> db.transactionWithResult {
                page(request.page) { size, start -> queries.movements(request.itemId, size, start, ::Movement) }
                    .copy(stockSnapshot = stockSnapshot(request.itemId))
            }
            is OpenDocument -> RecordResult(200, listOf(media.open(request.id)))
            is AddDocument, is AddPhoto, is ReplaceDocument -> invalid("invalidMedia")
            is CreatePlant -> write { StageCatalog(db, now).describe(plants.create(request, now)) }
            is RecordStage -> write {
                requirePlant(request.plantId)
                val catalog = StageCatalog(db, now)
                if (request.stage.trim().startsWith(LOCAL_STAGE_PREFIX) && request.stage.trim() !in catalog.names) invalid("stageChanged")
                catalog.describe(changeStage(request))
            }
            is AddEntry -> saveEntry(request, attachment)
            is AddReminder -> write {
                requirePlant(request.plantId)
                addReminder(request)
            }
            is UpdateReminder -> write {
                if (request.dueAt !in 1..MAX_TIME) invalid()
                val started = queries.stageReminderStart(request.id).executeAsOneOrNull()
                if (started != null && request.dueAt <= started) invalid("invalidStageDeadline")
                if (queries.updateReminder(request.label.label(), request.dueAt, request.id).value != 1L) missing()
                RecordResult(200)
            }
            is CompleteReminder -> write {
                if (queries.completeReminder(now, request.id).value != 1L) missing()
                RecordResult(200)
            }
            is CreateItem -> write {
                if (request.decimals !in 0..6) invalid()
                val item = StockItem(newId(), request.name.label(), request.unit.label(24), request.decimals.toLong(), 0, now)
                with(item) { queries.insertItem(id, name, unit, decimals, now) }
                created(item)
            }
            is MoveStock -> write {
                val balance = queries.balance(request.itemId).executeAsOneOrNull() ?: missing()
                move(request.itemId, balance, request.delta)
            }
            is RecordMovement -> write {
                val item = queries.item(request.itemId, ::StockItem).executeAsOneOrNull() ?: missing()
                val amount = request.quantity.stockUnits(item.decimals.toInt(), wholeDigits = 19)
                val delta = when (request.kind) {
                    "receipt" -> amount
                    "issue" -> -amount
                    else -> invalid()
                }
                move(item.id, item.balance, delta)
            }
        }
    }

    // Use local midnight boundaries from the device. A day can be shorter or longer than 24 hours.
    private fun calendarCounts(days: List<Long>, history: Boolean, site: String?): List<Long> {
        if (days.isEmpty()) return emptyList()
        // The first and last weeks can extend outside the range of recordable dates.
        val margin = 43L * 24 * 3_600_000
        if (days.size !in 2..43 || days.any { it !in -margin..(MAX_TIME + margin) } ||
            days.zipWithNext().any { (a, b) -> b - a !in 1..(30L * 3_600_000) }
        ) invalid()
        // Count timestamps only. Fetch descriptions for the requested page separately.
        val times = if (history) db.activityQueries.calendarTimes(days.first(), days.last(), site)
            else queries.calendarDueTimes(days.first(), days.last(), site)
        return times.execute { cursor ->
            val counts = MutableList(days.lastIndex) { 0L }
            var index = 0
            while (cursor.next().value) {
                checkCancelled()
                val due = checkNotNull(cursor.getLong(0))
                while (due >= days[index + 1]) index++
                counts[index]++
            }
            QueryResult.Value(counts)
        }.value
    }

    internal fun batch(request: BatchPlants): RecordResult = with(request) {
        if (plantIds.size !in 1..50 || plantIds.distinct().size != plantIds.size) invalid("batchChanged")
        val rows = db.dashboardQueries.selected(siteId, plantIds).executeAsList()
        if (rows.size != plantIds.size) throw LocalFailure(409, "batchChanged")
        if (kind != "move" && (room != null || zone != null)) invalid()
        when (kind) {
            "move" -> {
                if (stage != null || dueAt != null || label != null) invalid()
                plants.move(request, rows, now)
            }
            "stage" -> {
                if (stage == null || stage !in StageCatalog(db, now).keys) invalid()
                for (row in rows) {
                    checkCancelled()
                    if (needsHarvestWeight(row.stage, stage)) invalid("harvestWeightIndividual")
                    if (row.stage != stage) changeStage(RecordStage(row.id, stage, dueAt = dueAt, reminderLabel = label))
                }
            }
            "reminder" -> {
                if (stage != null || dueAt == null || label == null) invalid()
                for (row in rows) {
                    checkCancelled()
                    addReminder(AddReminder(row.id, label, dueAt))
                }
            }
            else -> invalid()
        }
        RecordResult(200)
    }

    internal fun changeStage(request: RecordStage, requireWeight: Boolean = false): RecordResult {
        val stage = request.stage.label()
        val start = request.startedAt ?: now
        if (stage in queries.adjacentStages(request.plantId, start).executeAsList()) invalid("sameStage")
        val current = queries.stagesWithDeadlines(request.plantId, 1, 0, ::Stage).executeAsOneOrNull()
        val isLatest = current == null || start >= current.startedAt
        val workspace = db.workspaceQueries
        val origin = if (isLatest) workspace.origin(request.plantId).executeAsOneOrNull() else null
        if (origin?.mother == 1L) invalid("motherHeld")
        val source = if (isLatest) current?.stage else queries.stageAt(request.plantId, start).executeAsOneOrNull()
        val weight = if (requireWeight || needsHarvestWeight(source, stage)) {
            if (request.harvestWeightGrams.isNullOrBlank()) invalid("stageWeightRequired")
            request.harvestWeightGrams.canonicalGrams() ?: invalid("harvestWeightInvalid")
        } else {
            if (request.harvestWeightGrams != null) invalid("harvestWeightUnexpected")
            null
        }
        if ((request.dueAt == null) != (request.reminderLabel == null)) invalid("invalidStageDeadline")
        // Backdating a stage must not move the plant or create a new live reminder.
        val plan = if (isLatest && request.startedAt == null) {
            db.stagePlanQueries.plan(stage, request.plantId).executeAsOneOrNull()
        } else null
        val due = request.dueAt ?: plan?.days?.takeIf { it > 0 }?.let { start + it * STAGE_DAY_MS }
        if (due != null && (!isLatest || due <= start || due > MAX_TIME || stage == "archived")) {
            invalid("invalidStageDeadline")
        }
        // Historical inserts and cuttings never consume seed stock.
        if (isLatest && stage == "sowing" && origin?.parent_id == null && origin?.seed_movement == null &&
            !workspace.everSown(request.plantId).executeAsOne()
        ) {
            val strain = plants.get(request.plantId).strainId
            workspace.seedLink(strain).executeAsOneOrNull()?.let { itemId ->
                val item = queries.item(itemId, ::StockItem).executeAsOneOrNull() ?: missing()
                if (item.decimals != 0L) invalid("stockWhole")
                val movement = move(itemId, item.balance, -1).data.single()
                workspace.originSave(request.plantId, null, movement.id, 0)
            }
        }
        val next = addStage(request.plantId, stage, start)
        if (weight != null) queries.setHarvestWeight(weight, next.id)
        if (plan?.room_id != null) {
            val currentPlace = db.stagePlanQueries.currentPlace(request.plantId).executeAsOneOrNull()
            if (plan.room_id != currentPlace?.room_id || plan.zone_id != currentPlace.zone_id) {
                db.dashboardQueries.place(request.plantId, plan.room_id, plan.zone_id, now)
            }
        }
        // A stage and its optional reminder share an ID. Manual reminders have their own IDs.
        if (isLatest && current?.stageDueAt != null) {
            queries.closeStageReminder(now, current.id, current.plantId)
        }
        if (due != null) {
            queries.insertReminder(next.id, next.plantId, checkNotNull(request.reminderLabel ?: plan?.reminder).label(), due, now)
        }
        return created(next.copy(stageDueAt = due, harvestWeightGrams = weight))
    }

    private fun addReminder(request: AddReminder): RecordResult {
        if (request.dueAt !in 1..MAX_TIME) invalid()
        val reminder = Reminder(newId(), request.plantId, request.label.label(), request.dueAt, now)
        with(reminder) { queries.insertReminder(id, plantId, label, dueAt, now) }
        return created(reminder)
    }

    internal fun move(
        itemId: String, balance: Long, delta: Long, id: String = newId(), selected: String? = null,
    ): RecordResult {
        if (managedItems != null && itemId !in managedItems) throw LocalFailure(403, "accessDenied")
        val movement = Movement(id, itemId, delta, now)
        db.postStock(movement, balance, selected)
        return created(movement)
    }

    private fun itemSummary(id: String) = queries.itemSummary(id, ::StockItem).executeAsOneOrNull()

    private fun stockSnapshot(id: String) = itemSummary(id)?.let { item ->
        StockSnapshot(item, db.stockLedgerQueries.countRevision(id).executeAsOne().movements)
    }

    private fun write(block: () -> RecordResult) = db.transactionWithResult {
        val result = block()
        checkCancelled()
        result
    }

    private fun page(number: Int, query: (Long, Long) -> Query<LocalRecord>) = page(number, { it }, query)

    private fun <T : Any> page(number: Int, record: (T) -> LocalRecord, query: (Long, Long) -> Query<T>): RecordResult {
        if (number < 1) invalid("locations.validation.pageInvalid")
        val rows = query(RECORD_PAGE_SIZE + 1, (number - 1) * RECORD_PAGE_SIZE).executeAsList()
        checkCancelled()
        return RecordResult(200, rows.take(RECORD_PAGE_SIZE.toInt()).map(record), hasNext = rows.size > RECORD_PAGE_SIZE)
    }

    private fun checkGallery(target: LocalGalleryRequest) = with(target) {
        val count = listOfNotNull(plantId, strainId, locationId).size
        if (count > 1 || (count == 0 && target is AttachPhoto)) invalid()
        if ((locationId == null) != (locationType == null)) invalid("invalidLocation")
        if (target !is Documents) plantId?.let { requirePlant(it) }
        strainId?.let { db.localStrainById(it) }
        locationId?.let { id ->
            val exists = when (locationType) {
                "site" -> db.siteQueries.siteExists(id).executeAsOne()
                "room" -> db.workspaceQueries.room(id).executeAsOneOrNull() != null
                "zone" -> db.workspaceQueries.zone(id).executeAsOneOrNull() != null
                else -> invalid("invalidLocation")
            }
            if (!exists) missing()
        }
    }

    private fun linkPhoto(target: LocalGalleryRequest, documentId: String) = with(target) {
        plantId?.let { queries.linkPlantFile(it, documentId, null) }
        strainId?.let { queries.linkStrainPhoto(it, documentId) }
        locationId?.let { id ->
            queries.linkLocationPhoto(id.takeIf { locationType == "site" }, id.takeIf { locationType == "room" },
                id.takeIf { locationType == "zone" }, documentId)
        }
    }

    private fun requirePlant(id: String) {
        if (!queries.plantExists(id).executeAsOne()) missing()
    }

    private fun addStage(plantId: String, stage: String, start: Long): Stage {
        if (start !in 1..now) invalid()
        val row = Stage(newId(), plantId, stage, start, now)
        queries.insertStage(row.id, plantId, stage, start, now)
        return row
    }

    private fun careStock(care: LocalCare?): Map<String, StockItem> {
        val ids = care?.lines?.map { it.itemId }.orEmpty()
        if (ids.isEmpty()) return emptyMap()
        val stock = queries.careStock(ids, ::StockItem).executeAsList().associateBy { it.id }
        if (stock.size != ids.size) missing()
        return stock
    }

    private fun allowedCare(plantId: String, date: Long): List<String> {
        val timing = db.wateringQueries.timings(listOf(plantId)).executeAsOneOrNull() ?: return emptyList()
        return timing.actions(date, db.workspaceQueries.rule(timing.stage).executeAsOneOrNull())
    }

    private fun saveEntry(request: AddEntry, attachment: ByteArray?): RecordResult {
        val files = request.documents(attachment, now)
        val digest = if (request.care != null && request.files.isNotEmpty()) files.entryDigest() else null
        if (request.care != null) {
            val care = request.care.validated()
            queries.existingEntry(care.requestId, ::localEntry).executeAsOneOrNull()?.let { entry ->
                if (entry.plantId != request.plantId ||
                    entry.care?.copy(extraMovementIds = emptyList()) != care.copy(filesDigest = digest) ||
                    entry.note != care.caption(careStock(care), request.note) ||
                    (request.occurredAt != null && entry.occurredAt != request.occurredAt) ||
                    (digest == null && !attachment.contentEquals(entry.documentId?.let { media.bytes(media.open(it)) }))
                ) throw LocalFailure(409, "careConflict")
                return created(entry.withJournalSummary(files.size.toLong()))
            }
        }
        requirePlant(request.plantId)
        if (files.isEmpty()) return write { addEntry(request, null) }
        return media.save(files, checkCancelled) {
            val cover = files.firstOrNull { it.document.mimeType.startsWith("image/") }?.document?.id
            val result = addEntry(request, cover, filesDigest = digest, fileCount = files.size.toLong())
            val entryId = result.data.single().id
            for ((document) in files) {
                if (document.id != cover) queries.linkPlantFile(request.plantId, document.id, entryId)
            }
            result
        }
    }

    internal fun addEntry(
        request: AddEntry, documentId: String?, batchActions: List<String>? = null, filesDigest: String? = null,
        fileCount: Long = 0,
    ): RecordResult {
        val date = request.occurredAt ?: now
        if (date !in 1..now) invalid()
        val care = request.care?.validated()?.let {
            if (it.kind !in (batchActions ?: allowedCare(request.plantId, date))) invalid("stageCareUnavailable")
            it.copy(extraMovementIds = it.supplies.drop(1).map { newId() }, filesDigest = filesDigest)
        }
        val stock = careStock(care)
        val text = care?.caption(stock, request.note) ?: request.note.label(2000)
        val row = JournalEntry(care?.requestId ?: newId(), request.plantId, text, documentId, date, now, care = care)
        with(row) { queries.insertEntry(id, plantId, note, documentId, occurredAt, now, null, care) }
        if (care != null) {
            care.lines.forEachIndexed { index, line ->
                val item = stock.getValue(line.itemId)
                move(item.id, item.balance, -line.units(care.detail, item.decimals.toInt()), care.movementId(index))
            }
        }
        return created(row.withJournalSummary(fileCount))
    }

    internal companion object {
        const val MAX_TIME = 253402300799999L // Last millisecond in year 9999 UTC.
    }
}

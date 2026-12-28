package app.canabicultarr.engine

import app.canabicultarr.db.Fertilizer_period
import app.canabicultarr.db.Products
import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.Timings
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

internal fun RecordResult.csv(): String {
    assertEquals(200, status, error)
    val file = (data.single() as ExportedDocument).file
    assertTrue(file.name.endsWith(".csv"))
    return kotlin.io.encoding.Base64.decode(file.content).decodeToString()
}

class WorkspaceTest {

    @Test fun wateringFollowsOccurrenceTimeAcrossJournalPagesAndFixedModesOnlyReorderTheChoice() {
        val settings = "wateringSettings"
        val plain = "wateringPlain"
        val fertilizer = "wateringWithFertilizer"
        assertTrue(panel("rules").rows.any { it.screen == settings })
        assertEquals("alternate", panel(settings).fields.single().value)
        assertEquals(422, save(settings, "", "mode" to "invalid").status)
        fun check(expected: String, hint: String = "") {
            val journal = execute(Entries(first.id))
            assertEquals(200, journal.status)
            assertEquals(expected, journal.wateringPreferred)
            assertEquals(hint, journal.wateringHint)
            assertEquals(hint, (execute(GetPlant(first.id)).data.single() as Plant).wateringHint)
            assertEquals(hint, (execute(Plants(site.id)).data.single() as Plant).wateringHint)
        }
        check("")
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        check("")
        fun water(kind: String, date: Long) {
            assertEquals(201, execute(AddEntry(first.id, "", date, LocalCare(idForRecord(), kind, "Water", "1"))).status)
        }
        water(plain, 1000)
        water(fertilizer, 500)
        val note = LocalCare(idForRecord(), "maintenance", "Care", "wateringWithFertilizer")
        assertEquals(201, execute(AddEntry(first.id, "", 2000, note)).status)
        repeat(20) { assertEquals(201, execute(AddEntry(first.id, "Watering", 3000)).status) }
        assertTrue(execute(Entries(first.id)).hasNext)
        check(fertilizer, "wateringNextFertilizer")
        assertEquals(1000L, (execute(Plants(site.id, includeCovers = true)).data.single() as Plant).lastWatering)
        assertEquals(200, save(settings, "", "mode" to "water").status)
        check(plain)
        water(fertilizer, 4000)
        assertEquals(200, save(settings, "", "mode" to "fertilizer").status)
        check(fertilizer)
        assertEquals(200, save(settings, "", "mode" to "alternate").status)
        check(plain, "wateringNextPlain")
        assertEquals(200, save("rule", "growth", "watering" to "false").status)
        check("")
        assertNull((execute(GetPlant(first.id)).data.single() as Plant).lastWatering)
        assertNull((execute(Plants(site.id)).data.single() as Plant).lastWatering)
        assertEquals(200, save("rule", "growth", "watering" to "true").status)
        assertEquals(4000L, (execute(GetPlant(first.id)).data.single() as Plant).lastWatering)
    }

    @Test fun batchHintsReflectEachPlantsHistoryAndNeverImplyAMixedGroupHasOneSuggestion() {
        val ids = listOf(first.id, execute(CreatePlant(site.id, "Lily")).data.single().id)
        ids.forEach { assertEquals(201, execute(RecordStage(it, "growth")).status) }
        val group = Workspace("wateringPlain", site.id, plantIds = ids)
        fun hints() = execute(group).panel!!.rows.map { it.label }.filter { it.startsWith("wateringNext") }
        assertTrue(hints().isEmpty())
        val plain = LocalCare(idForRecord(), "wateringPlain", "Water", "1")
        assertEquals(201, execute(AddEntry(first.id, "", care = plain)).status)
        assertEquals(listOf("wateringNextMixed"), hints())
        val fields = mapOf("caption" to "Water", "detail" to "1", "note" to "")
        assertEquals(200, execute(group.copy(save = true, values = fields)).status)
        assertEquals(listOf("wateringNextFertilizer"), hints())
        assertEquals(200, save("wateringSettings", "", "mode" to "water").status)
        assertTrue(hints().isEmpty())
    }

    @Test fun stageOptionsApplyToOpenFormsAndDoNotInvalidateExistingEntries() {
        val care = AddEntry(first.id, "", care = LocalCare(idForRecord(), "maintenance", "Care", "Inspect"))
        assertTrue(panel("rule", "planned").fields.none { it.key in setOf("watering", "maintenance") })
        assertEquals("stageCareUnavailable", execute(care).error)
        assertEquals(201, execute(AddEntry(first.id, "Note")).status)
        val other = execute(CreatePlant(site.id, "Lily")).data.single().id
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        assertEquals(201, execute(RecordStage(other, "flowering")).status)
        val form = Workspace("wateringPlain", site.id, plantIds = listOf(other, first.id))
        assertEquals(200, execute(form).status)
        assertEquals(422, save("rule", "growth", "icon" to "unknown").status)
        assertEquals(200, save("rule", "growth", "icon" to "bell", "watering" to "false").status)
        val plant = execute(GetPlant(first.id)).data.single() as Plant
        assertEquals(stageSymbols.getValue("bell"), plant.stageIcon)
        assertEquals(listOf("maintenance"), plant.careActions)
        assertEquals(plant.careActions, execute(Entries(first.id)).careActions)
        val submit = form.copy(save = true, values = mapOf("detail" to "1", "caption" to "Watering", "note" to ""))
        assertEquals("batchCareIneligible", execute(submit).error)
        assertTrue(execute(Entries(other)).data.isEmpty())
        val accepted = execute(care)
        assertEquals(201, accepted.status)
        assertEquals(200, save("rule", "growth", "maintenance" to "false").status)
        assertEquals(accepted.data, execute(care).data)
        assertEquals("stageCareUnavailable", execute(care.copy(care = care.care!!.copy(requestId = idForRecord()))).error)
        assertEquals(2, execute(Entries(first.id)).data.size)
    }

    @Test fun customStagesKeepIdentityAcrossMovesRulesAndRenames() {
        assertEquals(200, save("newStage", "", "name" to "Rest", "after" to "growth",
            "days" to "4", "reminder" to "Inspect", "next" to "flowering").status)
        fun choices() = execute(Plants(site.id)).stageOptions
        val stage = choices().single { it.name == "Rest" }.value
        assertEquals(200, save("newStage", "", "name" to "Review", "after" to stage).status)
        val secondStage = choices().single { it.name == "Review" }.value
        assertEquals(listOf("Rest", "Review"), choices().filter { it.name.isNotEmpty() }.map { it.name })
        val target = panel("moveTargets", "${site.id}:$stage").rows.single { it.label == "zone" }
        assertEquals(200, save("moveTarget", target.id).status)
        assertEquals(200, save("strainRule", "${first.strainId}:$stage", "days" to "2", "reminder" to "Short").status)
        val other = execute(CreatePlant(site.id, "Lily")).data.single().id
        assertEquals(200, execute(BatchPlants(site.id, listOf(first.id, other), "stage", stage = stage)).status)
        assertEquals(200, save("rule", stage, "name" to "save", "after" to secondStage).status)
        val reordered = choices()
        assertEquals(listOf("Review", "save"), reordered.filter { it.name.isNotEmpty() }.map { it.name })
        assertEquals(stage, reordered.single { it.name == "save" }.value)
        val plant = execute(GetPlant(other)).data.single() as Plant
        assertEquals("Shelf", plant.zone)
        assertEquals("save", plant.stageName)
        assertEquals("save", plant.nextReminderStageName)
        assertEquals(plant.stageStartedAt!! + 4 * STAGE_DAY_MS, plant.nextDueAt)
        val latest = execute(Stages(first.id)).data.first() as Stage
        assertEquals("save", latest.stageName)
        assertEquals(latest.startedAt + 2 * STAGE_DAY_MS, latest.stageDueAt)
        assertEquals("save", (execute(Reminders(first.id)).data.single() as Reminder).reminderStageName)
        assertTrue(execute(Agenda()).data.all { (it as ScheduledReminder).reminderStageName == "save" })
        assertEquals(2, execute(Agenda(history = true)).data.count { (it as ScheduledReminder).label == "save" })
        assertEquals("flowering", panel("lifecycle", first.id).fields.single().value)
        assertEquals("save", panel("rules").stageNames[stage])
        assertEquals(2, panel("siteActivity", "${site.id}:all").rows.count { it.detail == "save" })
        assertEquals("stageInUse", panel("deleteStage", stage).rows.single().label)
    }

    @Test fun customStageRemovalRejectsStaleSelectionsAndReferencedStages() {
        fun create(name: String) = save("newStage", "", "name" to name)
        fun remove(stage: String) = execute(Workspace("deleteStage", stage, save = true))
        assertEquals(422, create("x".repeat(81)).status)
        assertEquals(422, save("newStage", "", "name" to "Review", "after" to "archived").status)
        assertEquals(200, create("Review").status)
        assertEquals("workspaceDuplicate", create(" REVIEW ").error)
        val stage = panel("rules").stageNames.keys.single()
        assertEquals(200, save("rule", "growth", "next" to stage).status)
        assertEquals(422, remove(stage).status)
        assertEquals(200, save("rule", "growth", "next" to "").status)
        assertEquals(200, remove(stage).status)
        assertEquals(422, remove("growth").status)
        assertEquals("stageChanged", execute(RecordStage(first.id, stage)).error)
        assertEquals(422, execute(BatchPlants(site.id, listOf(first.id), "stage", stage = stage)).status)
        assertEquals("planned", (execute(Stages(first.id)).data.single() as Stage).stage)
        assertEquals(200, create("Review").status)
        val replacement = panel("rules").stageNames.keys.single()
        assertNotEquals(stage, replacement)
        assertEquals(201, execute(RecordStage(first.id, replacement)).status)
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        assertEquals(422, remove(replacement).status)
        assertEquals("Review", (execute(Stages(first.id)).data[1] as Stage).stageName)
    }

    @Test fun fullStageListKeepsItsEndpointsAndRejectsLateCreations() {
        val fields = panel("newStage").fields.associate { it.key to it.value } + ("after" to "maturation")
        fun insert(name: String) = execute(Workspace("newStage", save = true, values = fields + ("name" to name)))
        repeat(MAX_STAGES - PlantSummary.stages.size) { assertEquals(200, insert("Phase $it").status) }
        assertFalse(panel("rules").rows.any { it.screen == "newStage" })
        assertEquals("stageLimit", insert("Late").error)
        val options = execute(Stages(first.id)).stageOptions
        assertEquals(MAX_STAGES, options.size)
        assertEquals("planned", options.first().value)
        assertEquals("Phase 0", options[options.lastIndex - 1].name)
        assertEquals("archived", options.last().value)
        assertEquals(200, save("deleteStage", options[options.lastIndex - 1].value).status)
        assertEquals(200, insert("Late").status)
    }

    @Test fun harvestWeightIsRequiredOnlyForTheRightTransitionAndSurvivesArchival() {
        val plant = first.id
        val maturation = RecordStage(plant, "maturation")
        assertEquals("harvestWeightUnexpected", execute(maturation.copy(harvestWeightGrams = "5")).error)
        assertEquals(201, execute(RecordStage(plant, "curing")).status)
        val before = execute(Stages(plant)).data
        assertEquals("stageWeightRequired", execute(maturation).error)
        for (invalid in listOf("0", "-1", "1.111", "2,2.2", "1e2", "10000000000", "NaN")) {
            assertEquals("harvestWeightInvalid", execute(maturation.copy(harvestWeightGrams = invalid)).error)
        }
        val other = execute(CreatePlant(site.id, "Lily")).data.single().id
        val group = BatchPlants(site.id, listOf(other, plant), "stage", stage = "maturation")
        assertEquals("harvestWeightIndividual", execute(group).error)
        assertEquals("planned", (execute(GetPlant(other)).data.single() as Plant).stage)
        assertEquals(before, execute(Stages(plant)).data)

        assertEquals(200, save("lifecycle", plant, "harvestWeightGrams" to "125,5").status)
        assertEquals("sameStage", execute(maturation.copy(harvestWeightGrams = "125.50")).error)
        assertEquals(201, execute(RecordStage(plant, "archived")).status)
        val history = execute(Stages(plant)).data.filterIsInstance<Stage>()
        assertEquals(listOf(null, "125.50", null, null), history.map { it.harvestWeightGrams })
        assertEquals("125.50", panel("plant", plant).rows.single { it.label == "harvestWeightGrams" }.detail)
        assertEquals("125.50", (execute(GetPlant(plant)).data.single() as Plant).harvestWeightGrams)
        assertNull((execute(GetPlant(other)).data.single() as Plant).harvestWeightGrams)
        assertEquals("125.50 g", panel("plantHistory", plant).rows.single().detail)
        assertTrue("125.50 g" in execute(ExportReport("siteActivity", "${site.id}:all")).csv())
        assertEquals(200, save("newTemplate", "", "name" to "Report", "body" to "{harvestWeightGrams} g").status)
        val template = panel("templates").rows.single { it.screen == "template" }
        assertEquals(200, save("useTemplate", plant, "template" to template.id).status)
        assertEquals("125.50 g", (execute(Entries(plant)).data.single() as JournalEntry).note)
    }

    @Test fun harvestWeightCanBeRequiredByACustomActionAndEditedOnANewTransition() {
        val plant = first.id
        execute(RecordStage(plant, "rack_drying"))
        assertEquals(200, save("newStagePath", "rack_drying", "name" to "Weigh", "target" to "curing",
            "requiresHarvestWeight" to "true").status)
        val link = panel("lifecycle", plant).rows.single { it.screen == "applyStagePath" }
        assertTrue(panel(link.screen, link.id).fields.single().required)
        assertEquals(422, save(link.screen, link.id).status)
        assertEquals(200, save(link.screen, link.id, "harvestWeightGrams" to "9999999999.99").status)
        assertEquals("stagePathChanged", execute(Workspace(link.screen, link.id, save = true)).error)
        val maturity = RecordStage(plant, "maturation", harvestWeightGrams = "0.01")
        assertEquals(201, execute(maturity).status)
        assertEquals("0.01", panel("plant", plant).rows.single { it.label == "harvestWeightGrams" }.detail)
        assertEquals(setOf("Weigh · 9999999999.99 g", "0.01 g"), panel("plantHistory", plant).rows.map { it.detail }.toSet())
    }

    @Test fun namedTransitionsKeepTheirOwnHistoryAndRejectStaleConfirmations() {
        fun create(source: String, name: String, target: String, order: String = "1") =
            save("newStagePath", source, "name" to name, "target" to target, "order" to order)
        fun choices() = panel("lifecycle", first.id).rows.filter { it.screen == "applyStagePath" }
        fun confirm(id: String) = execute(Workspace("applyStagePath", id, save = true))
        fun latest() = execute(Stages(first.id)).data.first() as Stage
        assertEquals(422, execute(Workspace("newStagePath", "archived")).status)
        assertEquals(422, create("planned", "Stay", "planned").status)
        assertEquals("stagePathOrderInvalid", create("planned", "Start", "growth", "0").error)
        assertEquals(200, create("planned", "Start", "growth", "2").status)
        assertEquals("workspaceDuplicate", create("planned", " START ", "cutting").error)
        assertEquals(200, create("planned", "Take cutting", "cutting").status)
        assertEquals(200, create("growth", "Start", "planned").status)
        assertEquals(listOf("Take cutting", "Start"), choices().map { it.name })
        assertEquals("sowing", panel("lifecycle", first.id).fields.single().value)
        val (oldChoice, old) = choices()
        val path = panel("stagePaths", "planned").rows.single { it.name == "Start" }
        assertEquals(200, save("stagePath", path.id, "name" to "Begin").status)
        assertEquals("stagePathChanged", confirm(old.id).error)
        assertEquals(200, save("rule", "growth", "days" to "5", "reminder" to "Check").status)
        val start = choices().last()
        assertEquals("growth", panel(start.screen, start.id).rows.last().badge)
        assertEquals(200, confirm(start.id).status)
        val stage = latest()
        assertEquals("growth", stage.stage)
        assertEquals(stage.startedAt + 5 * STAGE_DAY_MS, stage.stageDueAt)
        val updated = panel("stagePaths", "planned").rows.single { it.name == "Begin" }
        assertEquals(200, save("deleteStagePath", updated.id).status)
        assertEquals("Begin", latest().actionName)
        val back = choices().single()
        assertEquals(200, save("plantSettings", first.id, "mother" to "true").status)
        assertEquals("motherHeld", confirm(back.id).error)
        assertEquals(200, save("plantSettings", first.id, "mother" to "false").status)
        assertEquals(200, confirm(back.id).status)
        assertEquals("planned", latest().stage)
        assertEquals("stagePathChanged", confirm(back.id).error)
        assertEquals("stagePathChanged", confirm(oldChoice.id).error)
        assertEquals(3, execute(Stages(first.id)).data.size)
    }

    @Test fun anActionOnTheNextPageCanBeFoundAndAppliedById() {
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                for (i in 1..RECORD_PAGE_SIZE + 1) {
                    db.stagePathsQueries.insertPath(idForRecord(), "planned", "growth", "Option $i", "option $i", i, 0)
                }
            }
        }
        val name = "Option ${RECORD_PAGE_SIZE + 1}"
        val found = execute(Workspace("stagePaths", "planned", search = name.uppercase()))
        val path = found.panel!!.rows.single { it.screen == "stagePath" }
        val request = Workspace("lifecycle", first.id)
        assertTrue(execute(request).hasNext)
        val last = execute(request.copy(page = 2))
        assertFalse(last.hasNext)
        val choice = last.panel!!.rows.single { it.screen == "applyStagePath" }
        assertEquals(path.id, choice.id.substringAfterLast(':'))
        assertEquals(200, save(choice.screen, choice.id).status)
        assertEquals(name, (execute(Stages(first.id)).data.first() as Stage).actionName)
    }

    @Test fun aNamedSowingActionConsumesOneSeedOnlyOnSuccessfulConfirmation() {
        val stock = execute(CreateItem("Seeds", "pcs", 0)).data.single().id
        assertEquals(200, save("item", stock, "kind" to "stockSeed").status)
        assertEquals(200, save("seedLink", first.strainId, "item" to stock).status)
        assertEquals(200, save("newStagePath", "planned", "name" to "Sow", "target" to "sowing").status)
        val choice = panel("lifecycle", first.id).rows.single { it.screen == "applyStagePath" }
        val confirm = Workspace(choice.screen, choice.id, save = true)
        assertEquals("insufficientStock", execute(confirm).error)
        assertNull((execute(Stages(first.id)).data.single() as Stage).actionName)
        execute(MoveStock(stock, 2))
        assertEquals(200, execute(confirm).status)
        assertEquals("stagePathChanged", execute(confirm).error)
        assertEquals(1L, (execute(GetItem(stock)).data.single() as StockItem).balance)
        assertEquals("Sow", (execute(Stages(first.id)).data.first() as Stage).actionName)
    }


    @Test fun laterPlacesStaySelectableAndAnUntargetedIssueCanSpanMultipleBatches() {
        val item = execute(CreateItem("Cable", "m", 2)).data.single().id
        execute(MoveStock(item, 101))
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                for (n in 100..200) {
                    val id = idForRecord()
                    db.workspaceQueries.insertPreset(id, "places", "Bin $n", "bin $n", "")
                    db.stockPlacesQueries.put(item, id, 1)
                }
            }
        }
        val tail = execute(Workspace("stockPlaces", item, search = "bin 200")).panel!!.rows.single { it.name == "Bin 200" }
        val field = panel(tail.screen, tail.id).fields.single { it.key == "location" }
        assertEquals(tail.id.substringAfter(':'), field.value)
        assertTrue(field.options.any { it.value == field.value })
        assertEquals(201, execute(MoveStock(item, -101)).status)
        open().use { assertEquals(0L, ProfileDatabase(it).stockPlacesQueries.allocated(item).executeAsOne()) }
        assertEquals(2, execute(Movements(item)).data.size)
    }

    @Test fun splitStockDoesNotInflateUsageOrAllowOverdrawingOneLocation() {
        val item = execute(CreateItem("Wire", "m", 2)).data.single().id
        for (name in listOf("Front", "Back")) assertEquals(200, save("newPlace", "", "name" to name).status)
        val locations = panel("places").rows.filter { it.screen == "place" }.associate { it.name to it.id }
        val front = locations.getValue("Front")
        val back = locations.getValue("Back")
        fun transfer(from: String, to: String, amount: String) = save("stockMove", item,
            "source" to from, "target" to to, "quantity" to amount)
        fun amounts() = panel("stockPlaces", item).rows.filter { it.screen == "stockAt" }.associate {
            it.id.substringAfter(':') to it.detail
        }
        assertEquals(201, execute(MoveStock(item, 1000)).status)
        assertEquals(200, transfer(UNASSIGNED_STOCK, front, "6,25").status)
        assertEquals(200, transfer(front, back, "2.50").status)
        val before = mapOf(UNASSIGNED_STOCK to "3.75 m", front to "3.75 m", back to "2.50 m")
        assertEquals(before, amounts())
        assertEquals("invalidQuantity", transfer(front, back, "0.001").error)
        assertEquals("stockSamePlace", transfer(front, front, "1").error)
        assertEquals("insufficientStock", transfer(back, front, "2.51").error)
        assertEquals("insufficientStock", save("stockAt", "$item:$back", "kind" to "issue", "quantity" to "2.51").error)
        assertEquals(422, transfer(front, item, "1").status)
        assertEquals(before, amounts())
        assertEquals(1, execute(Movements(item)).data.size)
        assertEquals("0.00 m", panel("stockReport").rows.single().detail)
        assertEquals(item, execute(Workspace("stock", search = "back")).panel!!.rows.single().id)
        assertEquals(listOf("2.50 m", "6.25 m"), panel("stockTransfers", item).rows.map { it.detail })

        assertEquals(200, save("item", item, "location" to front).status)
        assertEquals(before, amounts())
        assertEquals(201, execute(MoveStock(item, 25)).status)
        assertEquals("4.00 m", amounts()[front])
        assertEquals(200, save("stockAt", "$item:$back", "kind" to "receipt", "quantity" to "1").status)
        assertEquals(201, execute(MoveStock(item, -800)).status)
        assertEquals(mapOf(UNASSIGNED_STOCK to "0.00 m", front to "0.00 m", back to "3.25 m"), amounts())
        assertEquals(200, transfer(back, UNASSIGNED_STOCK, "3.25").status)
        assertEquals(325L, (execute(GetItem(item)).data.single() as StockItem).balance)
    }

    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, path, check).execute(request)
    }
    private fun panel(screen: String, id: String = "") = assertNotNull(execute(Workspace(screen, id)).panel, screen)
    private fun save(screen: String, id: String = "", vararg edits: Pair<String, String>): RecordResult {
        val fields = panel(screen, id).fields.associate { it.key to it.value }
        return execute(Workspace(screen, id, save = true, values = fields + edits))
    }

    private val site = localSites(SiteRequest.Create("East"), { false }, { path }, ::open).data.single()
    private val first = execute(CreatePlant(site.id, "Rose", "A", "Room", "Shelf")).data.single() as Plant

    @AfterTest fun cleanUp() { root.toFile().deleteRecursively() }

    @Test fun correctionsRequireAFreshRevisionAndCannotChangeArchivedRecords() {
        val entry = execute(AddEntry(first.id, "First observation")).data.single()
        val row = panel("plantHistory", first.id).rows.single()
        val correction = panel(row.screen, row.id).rows.single { it.screen == "entryCorrect" }
        val update = Workspace(correction.screen, correction.id, save = true,
            values = mapOf("note" to "Revised observation", "reason" to "Check"))
        assertEquals(422, execute(update.copy(values = update.values + ("reason" to " "))).status)
        assertEquals(422, execute(update.copy(values = update.values + ("note" to "First observation"))).status)
        assertEquals(200, execute(update).status)
        assertEquals(409, execute(update).status)
        assertTrue(execute(Workspace("journal", site.id, search = "first observation")).panel!!.rows.isEmpty())
        assertEquals("Revised observation", panel("plantHistory", first.id).rows.single().detail)
        val revised = execute(Entries(first.id)).data.single() as JournalEntry
        assertTrue(revised.corrected)
        assertEquals("Revised observation", revised.journalText ?: revised.note)
        assertEquals(0L, revised.attachmentCount)
        val fresh = panel("entryReview", entry.id).rows.single { it.screen == "entryCorrect" }
        assertEquals(201, execute(RecordStage(first.id, "archived")).status)
        assertFalse(panel("entryReview", entry.id).rows.any { it.screen in setOf("entryCorrect", "entryLibrary") })
        assertEquals(404, execute(update.copy(id = fresh.id)).status)
        assertEquals(404, execute(Workspace("entryLibrary", entry.id)).status)
    }

    @Test fun activeStrainsFollowTheLatestStageAtThisSiteAndKeepTheirShareWhenFiltered() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        fun overview(): WorkspaceRow {
            val rows = panel("overview", site.id).rows
            val totals = rows.single { it.screen == "locationReport" }.locationCounts
            assertEquals(execute(Plants(site.id)).plantCounts, totals)
            return rows.single { it.screen == "activeStrains" }
        }
        val empty = overview()
        assertEquals(0L, empty.activeStrainCount)
        assertTrue(empty.name.isEmpty())
        assertFalse(panel("activeStrains", site.id).canExport)

        val second = execute(CreatePlant(site.id, "Rose", "Another")).data.single() as Plant
        val other = execute(CreatePlant(site.id, "Iris")).data.single() as Plant
        val remote = execute(CreatePlant(west.id, "Rose")).data.single() as Plant
        val done = execute(CreatePlant(site.id, "Violet")).data.single() as Plant
        fun stage(plant: Plant, stage: String) {
            assertEquals(201, execute(RecordStage(plant.id, stage)).status)
        }
        stage(first, "growth")
        stage(second, "flowering")
        stage(other, "cutting")
        stage(remote, "growth")
        stage(done, "growth")
        stage(done, "maturation")
        val link = overview()
        assertEquals("Rose", link.name)
        assertEquals(2L, link.activeStrainCount)
        val rows = panel(link.screen, link.id).rows
        assertEquals(listOf("Rose", "Iris"), rows.map { it.name })
        assertEquals(listOf(StrainShare(2, 3), StrainShare(1, 3)), rows.map { it.strainShare })
        val filter = Workspace(link.screen, link.id, search = "irIS")
        assertEquals(rows.last(), execute(filter).panel!!.rows.single())
        val csv = execute(ExportReport(link.screen, link.id, filter.search)).csv()
        assertTrue("\"Iris\",\"1\",\"3\"" in csv && "Rose" !in csv)

        val rose = rows.first()
        val plants = panel(rose.screen, rose.id).rows
        assertEquals(listOf(first.id, second.id), plants.map { it.id })
        assertEquals("Room › Shelf", plants.first().detail)
        assertEquals("plant", plants.first().screen)
        for (search in listOf("#" + first.id.take(8), "ROOM", "Shelf")) {
            val result = execute(Workspace(rose.screen, rose.id, search = search)).panel!!
            assertEquals(plants.first(), result.rows.single())
            val export = execute(ExportReport(rose.screen, rose.id, search)).csv()
            assertTrue(first.id in export && second.id !in export && remote.id !in export)
        }
        val foreign = west.id + ":" + other.strainId
        assertEquals(404, execute(Workspace(rose.screen, foreign)).status)
        assertEquals(404, execute(ExportReport(rose.screen, foreign)).status)
        assertEquals(422, execute(Workspace(rose.screen, rose.id + ":bad")).status)
        stage(first, "archived")
        stage(second, "maturation")
        val remaining = overview()
        assertEquals("Iris", remaining.name)
        assertEquals(1L, remaining.activeStrainCount)
        assertTrue(panel(rose.screen, rose.id).rows.isEmpty())
    }

    @Test fun activeStrainRankBreaksTiesByIdAndExportsAllMatchesAcrossPages() {
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                for (i in 21 downTo 0) {
                    val id = "strain-" + i.toString().padStart(2, '0')
                    val name = "=Iris $i"
                    insertStrain(id, name, name.lowercase(), 1)
                    insertPlant("p-$id", site.id, id, null, 1)
                    insertStage("s-$id", "p-$id", "growth", 1, 1)
                }
            }
        }
        val link = panel("overview", site.id).rows.single { it.screen == "activeStrains" }
        assertEquals(22L, link.activeStrainCount)
        assertEquals("=Iris 0", link.name)
        val request = Workspace(link.screen, link.id)
        assertTrue(execute(request).hasNext)
        val last = execute(request.copy(page = 2))
        assertFalse(last.hasNext)
        assertEquals(listOf("=Iris 20", "=Iris 21"), last.panel!!.rows.map { it.name })
        val filtered = execute(request.copy(search = "iris 21")).panel!!.rows.single()
        assertEquals(StrainShare(1, 22), filtered.strainShare)
        val csv = execute(ExportReport(link.screen, link.id)).csv().trimEnd().lines()
        assertEquals(23, csv.size)
        assertTrue("'=Iris 0" in csv[1] && "'=Iris 21" in csv.last())
    }

    @Test fun stageBreakdownKeepsInactiveStagesReachableAndCustomStagesInCycleOrder() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        fun overview() = panel("overview", site.id).rows.single { it.screen == "stageReport" }
        val link = overview()
        assertEquals(emptyList(), link.stageDistribution)
        assertFalse(panel(link.screen, west.id).canExport)
        val planned = panel(link.screen, link.id).rows.single()
        assertEquals("planned", planned.label)
        assertEquals("1", planned.name)
        assertEquals(first.id, panel(planned.screen, planned.id).rows.single().id)

        assertEquals(200, save("newStage", "", "name" to "=Observe", "after" to "growth").status)
        val key = execute(Plants(site.id)).stageOptions.single { it.name == "=Observe" }.value
        fun add(stage: String, location: String = site.id) {
            val plant = execute(CreatePlant(location, "Iris")).data.single()
            assertEquals(201, execute(RecordStage(plant.id, stage)).status)
        }
        add("flowering")
        add("growth")
        add("growth", west.id)
        add("archived")
        add("maturation")
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        assertEquals(201, execute(RecordStage(first.id, key)).status)
        assertEquals(listOf(StageSlice("growth", 1), StageSlice(key, 1), StageSlice("flowering", 1)),
            overview().stageDistribution)
        val report = panel(link.screen, link.id)
        assertTrue(report.canExport)
        assertFalse(report.searchable)
        assertEquals(listOf("growth", key, "flowering", "maturation", "archived"), report.rows.map { it.label })
        assertEquals(List(3) { StrainShare(1, 3) }, report.rows.mapNotNull { it.stageShare })
        assertEquals(listOf("1", "1"), report.rows.takeLast(2).map { it.name })
        val csv = execute(ExportReport(link.screen, link.id)).csv()
        assertTrue("\"'=Observe\",\"1\",\"1\",\"3\"" in csv && "\"archived\",\"1\",\"0\",\"3\"" in csv)
        assertEquals(422, execute(ExportReport(link.screen, link.id, "growth")).status)
        val custom = report.rows[1]
        assertEquals(first.id, panel(custom.screen, custom.id).rows.single().id)
        assertTrue("\"'=Observe\",\"Room\",\"Shelf\"" in execute(ExportReport(custom.screen, custom.id)).csv())
        assertEquals(422, execute(Workspace(custom.screen, custom.id + ":bad")).status)
        assertEquals(422, execute(ExportReport(custom.screen, site.id + ":unknown")).status)
        assertEquals(404, execute(ExportReport(custom.screen, "missing:$key")).status)
    }

    @Test fun stagePlantSearchAndExportUseTheWholeStageAtOneSite() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        execute(CreatePlant(west.id, "Rose", "A", "Room", "Shelf"))
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                insertStrain("iris", "Iris", "iris", 1)
                repeat(21) {
                    insertPlant("p-$it", site.id, "iris", "Batch $it", 1)
                    insertStage("s-$it", "p-$it", "planned", 1, 1)
                }
            }
        }
        val link = panel("stageReport", site.id).rows.single()
        val request = Workspace(link.screen, link.id)
        assertTrue(execute(request).hasNext)
        val last = execute(request.copy(page = 2))
        val tail = last.panel!!.rows
        assertEquals(2, tail.size)
        assertFalse(last.hasNext)
        val csv = execute(ExportReport(link.screen, link.id)).csv().trimEnd().lines()
        assertEquals(23, csv.size)
        assertTrue(tail.last().id in csv.last())
        for (search in listOf("roSE", "Shelf", "Room", "#" + first.id.take(8))) {
            val filtered = execute(request.copy(search = search)).panel!!
            assertTrue(filtered.searchable && filtered.canExport)
            assertEquals(first.id, filtered.rows.single().id)
            assertEquals("plant", filtered.rows.single().screen)
            assertEquals(csv.take(2), execute(ExportReport(link.screen, link.id, search)).csv().trimEnd().lines())
        }
        assertFalse(execute(request.copy(search = "absent")).panel!!.canExport)
    }

    @Test fun stageDeadlinesUseTheCurrentStageAndIncludeTheExactSevenDayBoundary() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        val now = first.createdAt + 2 * STAGE_DAY_MS
        val last = now + 7 * STAGE_DAY_MS
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val q = db.recordsQueries
            val store = RecordStore(db, path) {}
            fun panelAt(screen: String) = WorkspaceController(db, Workspace(screen, site.id), now,
                PlantBrowser(db) {}, store, {}).execute().panel!!
            fun counts() = panelAt("overview").rows.single { it.screen == "stageDeadlines" }.deadlineCounts
            fun plantDue(id: String, due: Long, stage: String = "growth", parent: String = site.id) {
                q.insertPlant(id, parent, first.strainId, null, first.createdAt)
                q.insertStage("s-$id", id, stage, now - 100, now - 100)
                q.insertReminder("s-$id", id, "Check $id", due, now - 100)
            }
            q.insertReminder(idForRecord(), first.id, "Free reminder", now - 50, now - 100)
            assertEquals(DeadlineCounts(0, 0), counts())
            assertFalse(panelAt("stageDeadlines").canExport)
            q.insertStage("current", first.id, "growth", now - 100, now - 100)
            q.insertReminder("current", first.id, "Inspect leaves", now + 1, now - 100)
            plantDue("late", now - 1)
            plantDue("now", now)
            plantDue("last", last, "maturation")
            plantDue("outside", last + 1)
            plantDue("foreign", now, parent = west.id)
            plantDue("planned", now, "planned")
            plantDue("archived", now, "archived")
            plantDue("changed", now)
            q.insertStage("replacement", "changed", "flowering", now - 100, now)
            assertEquals(DeadlineCounts(2, 2), counts())
            val rows = panelAt("stageDeadlines").rows
            assertEquals(listOf("late", "now", first.id, "last"), rows.map { it.id })
            assertEquals(listOf(true, true, false, false), rows.map { it.warning })
            assertEquals(last, rows.last().at)
            assertEquals("growth", rows[2].badge)
            assertEquals("Inspect leaves · Rose · Room › Shelf", rows[2].detail)
            q.completeReminder(now, "s-late")
            q.updateReminder("Rescheduled", last + 10, "current")
            assertEquals(DeadlineCounts(1, 1), counts())
            assertEquals(listOf("now", "last"), panelAt("stageDeadlines").rows.map { it.id })
        }
    }

    @Test fun stageDeadlineSearchAndCsvApplyToTheWholeSiteBeforePaging() {
        val screen = "stageDeadlines"
        val due = first.createdAt + 2 * STAGE_DAY_MS
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                for (i in 21 downTo 0) {
                    val id = "target-" + i.toString().padStart(2, '0')
                    insertPlant(id, site.id, first.strainId, "Alba $i", first.createdAt)
                    insertStage("s-$id", id, "growth", first.createdAt, first.createdAt)
                    insertReminder("s-$id", id, "=Check progress", due, first.createdAt)
                }
                insertStage("earlier", first.id, "growth", first.createdAt, first.createdAt)
                insertReminder("earlier", first.id, "Visit", due - 1, first.createdAt)
            }
        }
        val view = Workspace(screen, site.id, search = "PROGRESS")
        val page = execute(view)
        assertTrue(page.hasNext)
        assertEquals("target-00", page.panel!!.rows.first().id)
        val last = execute(view.copy(page = 2))
        assertFalse(last.hasNext)
        assertEquals(listOf("target-20", "target-21"), last.panel!!.rows.map { it.id })
        for (term in listOf("room", "Shelf", "#" + first.id.take(8))) {
            val result = execute(view.copy(search = term)).panel!!.rows.single()
            assertEquals("plant", result.screen)
            assertEquals(first.id, result.id)
        }
        assertEquals("target-21", execute(view.copy(search = "Alba 21")).panel!!.rows.single().id)
        val csv = execute(ExportReport(screen, site.id, view.search)).csv().trimEnd().lines()
        assertEquals(23, csv.size)
        assertTrue("stage_due_at_utc" in csv.first() && "'=Check progress" in csv.last())
        assertTrue("target-21" in csv.last() && csv.none { first.id in it })
        assertEquals(24, execute(ExportReport(screen, site.id, "rose")).csv().trimEnd().lines().size)
        assertEquals(404, execute(Workspace(screen, "missing")).status)
        assertEquals(404, execute(ExportReport(screen, "missing")).status)
    }

    @Test fun siteOverviewKeepsOrderAndVisibilityPerSiteAndAlwaysAllowsReset() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        fun rows(id: String) = panel("overview", id).rows
        val initial = rows(site.id)
        val editor = initial.last()
        assertEquals("overviewLayout", editor.screen)
        val field = panel(editor.screen, editor.id).fields.single()
        val keys = field.options.map { it.value }
        assertEquals(initial.dropLast(1).map { it.label }, keys)
        assertEquals(keys.joinToString(","), field.value)
        fun update(order: List<String>) = save(editor.screen, editor.id, field.key to order.joinToString(",")).status
        val changed = keys.reversed().map { if (it == "locationReport") "-$it" else it }
        assertEquals(200, update(changed))
        assertEquals(initial.drop(1).dropLast(1).reversed() + editor, rows(site.id))
        assertEquals(keys + editor.label, rows(west.id).map { it.label })
        assertEquals(changed.joinToString(","), panel(editor.screen, editor.id).fields.single().value)

        val hidden = keys.map { "-$it" }
        assertEquals(200, update(hidden))
        assertEquals(listOf("overviewEmpty", editor.label), rows(site.id).map { it.label })
        assertEquals("East", panel("locations", site.id).subject)
        assertEquals(422, update(keys.drop(1)))
        assertEquals(422, update(keys + "unknown"))
        assertEquals(422, update(keys.map { if (it == "activeStrains") "-measurements" else it }))
        assertEquals(422, update(keys.map { if (it == "stageReport") "otherReport" else it }))
        assertEquals(404, execute(Workspace(editor.screen, idForRecord(), save = true,
            values = mapOf(field.key to field.value))).status)
        assertEquals(hidden.joinToString(","), panel(editor.screen, editor.id).fields.single().value)
        assertEquals(200, update(keys))
        assertEquals(initial, rows(site.id))
    }

    @Test fun overviewPdfKeepsOnlyVisibleSectionsInOrderAndRejectsStaleOrPartialRequests() {
        val request = ExportReport("overview", site.id)
        assertTrue(panel("overview", site.id).canExport)
        assertEquals(422, execute(request).status)
        assertEquals(404, execute(request.copy(id = "missing")).status)
        val keys = panel("overviewLayout", site.id).fields.single().options.map { it.value }
        fun show(vararg visible: String) {
            val value = (visible.toList() + (keys - visible.toSet()).map { "-$it" }).joinToString(",")
            assertEquals(200, save("overviewLayout", site.id, "sections" to value).status)
        }
        show("locations", "locationReport", "journal")
        val csv = execute(request.copy(format = "csv")).csv().trimEnd().lines().drop(1)
        assertEquals(listOf("locations", "locationReport", "journal"), csv.map { it.split('"')[3] }.distinct())
        assertTrue(csv.any { "Room › Shelf" in it && it.endsWith("\"1\"") })
        val response = execute(request)
        assertTrue(response.data.isEmpty())
        val pdf = assertNotNull(response.overviewPdf)
        assertEquals("East", pdf.site)
        assertTrue(pdf.filename.endsWith(".pdf"))
        val lines = pdf.pages.single()
        assertEquals(listOf("locations", "locationReport", "journal"), lines.filter { it.kind == "heading" }.map { it.label })
        assertEquals("1", lines.single { it.label == "pdfRooms" }.value)
        assertEquals("1", lines.single { it.label == "zonesList" }.value)
        assertEquals(listOf(1000), lines.single { it.name == "Room › Shelf" }.bars)
        assertEquals(422, execute(request.copy(search = "rose")).status)
        assertEquals(422, execute(request.copy(firstDay = "2025-01-01", dayStarts = listOf(1))).status)
        show()
        assertFalse(panel("overview", site.id).canExport)
        val empty = execute(request)
        assertEquals("overviewEmpty", empty.error)
        assertNull(empty.overviewPdf)
    }

    @Test fun overviewPdfRepeatsChartKeysAcrossPagesAndNeverReturnsATruncatedReport() {
        val firstDay = java.time.LocalDate.of(2025, 10, 1)
        val starts = (0L..30L).map { firstDay.plusDays(it).atStartOfDay(java.time.ZoneId.of("Europe/Paris")).toInstant().toEpochMilli() }
        val export = ExportReport("overview", site.id, firstDay = firstDay.toString(), dayStarts = starts)
        assertEquals(422, execute(export.copy(dayStarts = starts.dropLast(1))).status)
        assertEquals(422, execute(Workspace("overview", site.id, firstDay = export.firstDay, dayStarts = starts)).status)
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        execute(CreatePlant(west.id, "Outside", "Other", "Invisible"))
        val csv = execute(export.copy(format = "csv")).csv()
        assertFalse("Invisible" in csv)
        val activityLines = csv.lines().filter { "\"activityReport\"" in it }
        assertEquals(90, activityLines.size)
        assertTrue("2025-10-01" in activityLines.first() && "2025-10-30" in activityLines.last())
        val pdf = assertNotNull(execute(export).overviewPdf)
        assertTrue(pdf.pages.all { it.size in 1..23 && it.first().kind == "heading" })
        val activity = pdf.pages.filter { page -> page.any { it.kind == "day" } }
        assertEquals(2, activity.size)
        assertTrue(activity.all { page ->
            val start = page.indexOfFirst { it.label == "dailyActivity30" }
            start >= 0 && page[start + 1].kind == "legend"
        })
        val days = activity.flatten().filter { it.kind == "day" }
        assertEquals((0L..29L).map { firstDay.plusDays(it).toString() }, days.map { it.name })
        assertTrue(days.all { it.bars == listOf(0, 0, 0) })
        assertTrue(pdf.pages.flatten().none { it.name == "Invisible" })
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                with(db.recordsQueries) {
                    repeat(501) { i ->
                        insertStrain("v$i", "Été $i", "été $i", 1)
                        insertPlant("p$i", site.id, "v$i", null, 1)
                        insertStage("s$i", "p$i", "growth", 1, 1)
                    }
                }
            }
        }
        val large = execute(export)
        assertEquals("pdfTooLarge", large.error)
        assertNull(large.overviewPdf)
        assertTrue(execute(ExportReport("activeStrains", site.id)).csv().contains("Été 500"))
    }

    @Test fun dailyActivityUsesLocalMidnightsCountsImportedActionsOnceAndOpensTheSameDay() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        val remote = execute(CreatePlant(west.id, "Rose")).data.single().id
        val day = java.time.LocalDate.of(2025, 3, 27)
        val starts = (0L..7L).map { day.plusDays(it).atStartOfDay(java.time.ZoneId.of("Europe/Paris")).toInstant().toEpochMilli() }
        val link = panel("sitePeriods", site.id).rows.single { it.label == "dailyActivity7" }
        val request = Workspace(link.screen, link.id, firstDay = day.toString(), dayStarts = starts)
        val export = ExportReport(link.screen, link.id, firstDay = request.firstDay, dayStarts = starts)
        assertTrue(execute(request).panel!!.rows.all { it.dailyActivity!!.peak == 0L })
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                fun server(kind: String, changed: Boolean, at: Long) {
                    val id = idForRecord()
                    insertEntry(id, first.id, kind, null, at, at, PlantAction(kind, "growth", changed))
                    if (changed) insertStage(id, first.id, "growth", at, at)
                }
                fun care(kind: String, at: Long, plant: String = first.id) {
                    insertEntry(idForRecord(), plant, kind, null, at, at, null, LocalCare(idForRecord(), kind, "Care", "1"))
                }
                care("wateringPlain", starts.first() - 1)
                care("wateringWithFertilizer", starts.first())
                care("wateringPlain", starts[3])
                care("maintenance", starts[3], remote)
                server("created", true, starts[3])
                server("updated", false, starts[3])
                server("maintained", false, starts[3])
                server("repot_growth", true, starts[3])
                server("watered", false, starts[4] - 1)
                insertEntry(idForRecord(), first.id, "Watered by text only", null, starts[3], starts[3], null)
                val reminder = idForRecord()
                insertReminder(reminder, first.id, "Visit", starts[3], starts[3])
                completeReminder(starts[3], reminder)
                insertStage(idForRecord(), first.id, "flowering", starts[4], starts[4])
                care("maintenance", starts.last() - 1)
                care("wateringPlain", starts.last())
            }
        }
        val report = execute(request).panel!!
        assertEquals(8, report.rows.size)
        assertEquals(ActivityDay("", 3, 2, 2, 4), report.rows.first().dailyActivity)
        assertEquals("2025-04-02", report.rows[1].dailyActivity!!.day)
        assertEquals(ActivityDay("2025-03-27", 1, 0, 0, 4), report.rows.last().dailyActivity)
        val selected = report.rows[4]
        assertEquals(ActivityDay("2025-03-30", 2, 1, 1, 4), selected.dailyActivity)
        val lines = assertNotNull(execute(export.copy(screen = "overview", id = site.id)).overviewPdf).pages.flatten()
        val peak = lines.single { it.kind == "day" && it.name == "2025-03-30" }
        assertEquals("2 / 1 / 1", peak.value)
        assertEquals(listOf(500, 250, 250), peak.bars)
        val details = panel(selected.screen, selected.id)
        assertTrue(details.canExport)
        val actions = details.rows.filter { it.screen == "plant" }
        assertEquals(8, actions.size)
        assertTrue(actions.all { it.id == first.id && it.at!! in starts[3] until starts[4] })
        val detailCsv = execute(ExportReport(selected.screen, selected.id)).csv()
        assertTrue("Watered by text only" in detailCsv && "Visit" in detailCsv && "flowering" !in detailCsv)
        val csv = execute(export).csv().trimEnd().lines()
        assertEquals(8, csv.size)
        assertEquals("\"2025-03-30\",\"2\",\"1\",\"1\"", csv[4])
        assertEquals("\"2025-03-31\",\"0\",\"0\",\"1\"", csv[5])
        assertEquals("\"2025-04-02\",\"0\",\"1\",\"0\"", csv.last())
    }

    @Test fun dailyActivityValidatesTheSameCalendarForChartsAndExports() {
        val date = java.time.LocalDate.of(2025, 10, 1)
        val bounds = (0L..30L).map { date.plusDays(it).atStartOfDay(java.time.ZoneId.of("Europe/Paris")).toInstant().toEpochMilli() }
        val link = panel("sitePeriods", site.id).rows.single { it.label == "dailyActivity30" }
        val request = Workspace(link.screen, link.id, firstDay = date.toString(), dayStarts = bounds)
        fun check(query: Workspace, status: Int) {
            assertEquals(status, execute(query).status)
            assertEquals(status, execute(ExportReport(query.screen, query.id, query.search, query.firstDay, query.dayStarts)).status)
        }
        check(request, 200)
        check(request.copy(id = "missing:30"), 404)
        check(request.copy(dayStarts = bounds.dropLast(1)), 422)
        check(request.copy(firstDay = "2025-10-02"), 422)
        check(request.copy(dayStarts = bounds.toMutableList().apply { set(2, Long.MIN_VALUE) }), 422)
        check(request.copy(dayStarts = bounds.toMutableList().apply { set(2, get(1)) }), 422)
        check(request.copy(screen = "siteActivity"), 422)
        check(request.copy(search = "ignored"), 422)
        check(Workspace("activityDay", site.id + ":2025-10-01:1:2"), 422)
    }

    @Test fun overviewSummarizesOnlyThisSiteAndTheSelectedInclusiveCalendarDates() {
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        val other = execute(CreatePlant(west.id, "Rose", "B")).data.single() as Plant
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                val day = STAGE_DAY_MS
                for (time in listOf(day - 1, day, 2 * day - 1, 2 * day)) {
                    insertEntry(idForRecord(), first.id, "Visit", null, time, time, null)
                }
                insertStage(idForRecord(), first.id, "growth", day + 1, day + 1)
                val task = idForRecord()
                insertReminder(task, first.id, "Review", day - 1, 0)
                completeReminder(day + 3, task)
                insertEntry(idForRecord(), other.id, "Other site", null, day, day, null)
            }
        }
        val link = panel("overview", site.id).rows.single { it.screen == "sitePeriods" }
        val dates = panel(link.screen, link.id).rows.single { it.screen == "siteDates" }
        val openReport = execute(Workspace(dates.screen, dates.id, search = "1970-01-02")).panel!!
            .rows.single { it.screen == "siteActivity" }
        val report = panel(openReport.screen, openReport.id)
        assertEquals("East · 1970-01-02 UTC", report.subject)
        val totals = report.rows.filter { it.screen.isEmpty() }.associate { it.label to it.name }
        assertEquals(mapOf("agendaActivityCount" to "4", "activityPlants" to "1", "activityEntries" to "2",
            "activityStages" to "1", "activityTasks" to "1"), totals)
        val detail = report.rows.filter { it.screen == "plant" }
        assertEquals(4, detail.size)
        assertTrue(detail.all { it.id == first.id })
        assertEquals(listOf("Visit", "Review", "", "Visit"), detail.map { it.detail })
        assertTrue(report.canExport)
        val export = ExportReport(openReport.screen, openReport.id)
        val lines = execute(export).csv().trimEnd().split("\r\n")
        assertEquals(5, lines.size)
        assertTrue(lines.drop(1).all { it.contains(first.id) && it.startsWith("\"1970-01-02T") })
        assertTrue(lines[2].contains("Review"))
        assertEquals(404, execute(export.copy(id = "missing:30")).status)
        assertEquals(422, execute(export.copy(id = "${site.id}:8")).status)
        assertEquals(422, execute(export.copy(screen = "newDevice")).status)
        assertEquals(422, execute(Workspace("siteActivity", "${site.id}:8")).status)
        assertEquals(404, execute(Workspace("siteActivity", "missing:30")).status)
    }

    @Test fun harvestReportUsesTheLastWeighingPerPlantWithinTheSiteAndSelectedDays() {
        val link = panel("overview", site.id).rows.single { it.screen == "harvestPeriods" }
        assertEquals(0L, link.harvestCount)
        val menu = panel(link.screen, link.id).rows
        val all = menu.single { it.label == "stockAllTime" }
        assertFalse(panel(all.screen, all.id).canExport)
        val dates = menu.single { it.screen == "harvestDates" }
        val period = execute(Workspace(dates.screen, dates.id, search = "1970-01-02")).panel!!.rows.single {
            it.screen == "harvestReport"
        }
        val west = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        val second = execute(CreatePlant(site.id, "Rose", "B")).data.single() as Plant
        val third = execute(CreatePlant(site.id, "Iris")).data.single() as Plant
        val other = execute(CreatePlant(west.id, "Rose")).data.single()
        execute(CreatePlant(site.id, "Rose", "Unweighed"))
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                fun weigh(plant: String, time: Long, grams: String) {
                    val stage = idForRecord()
                    insertStage(stage, plant, "maturation", time, time)
                    setHarvestWeight(grams, stage)
                }
                val day = STAGE_DAY_MS
                weigh(first.id, day, "50.00")
                weigh(first.id, day, "0.10")
                weigh(first.id, day * 2, "80.00")
                weigh(second.id, day * 2 - 1, "0.20")
                weigh(third.id, day, "10.40")
                weigh(other.id, day, "200.00")
            }
        }
        execute(RecordStage(first.id, "archived"))
        val overview = panel("overview", site.id).rows.single { it.screen == link.screen }
        assertEquals("90.60", overview.detail)
        assertEquals(3L, overview.harvestCount)
        val rows = panel(period.screen, period.id).rows
        assertEquals(listOf("10.70", "10.40", "0.30"), rows.map { it.detail })
        assertEquals(listOf(3L, 1L, 2L), rows.map { it.harvestCount })
        val rose = rows.last()
        assertEquals("Rose", rose.name)
        val plants = panel(rose.screen, rose.id)
        assertEquals(listOf(second.id, first.id), plants.rows.map { it.id })
        assertEquals(listOf("0.20", "0.10"), plants.rows.map { it.detail })
        val csv = execute(ExportReport(rose.screen, rose.id)).csv()
        assertTrue(csv.contains("1970-01-02T23:59:59.999Z") && "0.10" in csv && "50.00" !in csv && "80.00" !in csv)
        val report = execute(Workspace(all.screen, all.id, search = "rOSE")).panel!!
        assertEquals("80.20", report.rows.first().detail)
        assertEquals(2L, report.rows.first().harvestCount)
        val filtered = execute(ExportReport(all.screen, all.id, search = "rose")).csv()
        assertTrue("\"Rose\",\"2\",\"80.20\"" in filtered && "Iris" !in filtered)
        assertFalse(execute(Workspace(all.screen, all.id, search = "missing")).panel!!.canExport)
        assertEquals(404, execute(ExportReport(rose.screen, "${west.id}:all:${third.strainId}")).status)
        assertEquals(422, execute(Workspace(rose.screen, period.id)).status)
        assertEquals(422, execute(ExportReport(all.screen, "${site.id}:invalid")).status)
    }

    @Test fun harvestSummarySpansAllPagesAndExportsEachStrainOnceWithExactGrams() {
        val id = "${site.id}:all"
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                repeat(22) { i ->
                    val name = "=A${i.toString().padStart(2, '0')}"
                    val strain = idForRecord()
                    insertStrain(strain, name, name.lowercase(), 1)
                    val plant = idForRecord()
                    insertPlant(plant, site.id, strain, null, 1)
                    val stage = idForRecord()
                    insertStage(stage, plant, "maturation", 1, 1)
                    setHarvestWeight("9999999999.99", stage)
                }
            }
        }
        val firstPage = execute(Workspace("harvestReport", id))
        assertTrue(firstPage.hasNext)
        val rows = firstPage.panel!!.rows
        assertEquals(21, rows.size)
        assertEquals("219999999999.78", rows.first().detail)
        assertEquals(22L, rows.first().harvestCount)
        val lastPage = execute(Workspace("harvestReport", id, page = 2))
        assertFalse(lastPage.hasNext)
        assertEquals(listOf("=A20", "=A21"), lastPage.panel!!.rows.map { it.name })
        val csv = execute(ExportReport("harvestReport", id)).csv().trimEnd().lines()
        assertEquals(23, csv.size)
        assertTrue(csv.last().contains("\"'=A21\""))
    }

    @Test fun csvEscapesQuotedAndMultilineNotesAndNeutralizesSpreadsheetExpressions() {
        val note = " \t=1+1,\"é\"\nsecond line"
        open().use { driver ->
            ProfileDatabase(driver).recordsQueries.insertEntry(idForRecord(), first.id, note, null, 1, 1, null)
        }
        val text = execute(ExportReport("siteActivity", "${site.id}:all")).csv()
        assertTrue(text.startsWith("\uFEFF\"occurred_at_utc\""))
        assertTrue(text.contains(",\"' \t=1+1,\"\"é\"\"\nsecond line\"\r\n"))
    }

    @Test fun inventoryFiltersBeforePagingAndKeepsThePreferredPlaceSeparateFromAllocations() {
        repeat(20) { execute(CreateItem("Cable $it", "m")) }
        val item = execute(CreateItem("Zinc", "ml", 2)).data.single().id
        assertTrue(execute(Items()).hasNext)
        assertNull((execute(Items(page = 2)).data.single() as StockItem).minimum)
        for (name in listOf("Shelf", "Drawer")) save("newPlace", "", "name" to name)
        val locations = panel("places").rows.associate { it.name to it.id }
        val shelf = locations.getValue("Shelf")
        val drawer = locations.getValue("Drawer")
        assertEquals(200, save("item", item, "kind" to "stockFertilizer", "minimum" to "1,25", "location" to shelf).status)
        execute(MoveStock(item, 125))
        assertEquals(200, save("stockMove", item, "source" to shelf, "target" to drawer, "quantity" to "0.5").status)
        val summary = execute(GetItem(item)).data.single() as StockItem
        assertEquals("stockFertilizer", summary.kind)
        assertEquals(125L, summary.minimum)
        assertEquals("Shelf", summary.place)
        for (term in listOf("", " SHELF ", "draw", "ZiNc")) {
            val result = execute(Items(search = term, lowOnly = true))
            assertFalse(result.hasNext)
            assertEquals(summary, result.data.single())
        }
        execute(MoveStock(item, 1))
        assertTrue(execute(Items(lowOnly = true)).data.isEmpty())
        assertEquals(126L, (execute(Items(search = "DRAW")).data.single() as StockItem).balance)
        assertEquals(422, execute(Items(search = "a".repeat(241))).status)
        assertEquals(422, execute(Items(search = "\u0000")).status)
    }

    @Test fun movementPagesIncludeTheMatchingBalanceAndDetectChangesEvenWhenTheTotalIsUnchanged() {
        val item = execute(CreateItem("Cable", "m")).data.single().id
        val initial = execute(Movements(item)).stockSnapshot!!
        assertEquals(0L, initial.movementCount)
        repeat(21) { execute(MoveStock(item, 1)) }
        val page = execute(Workspace("stockMovements", item))
        assertTrue(page.hasNext)
        val snapshot = page.stockSnapshot!!
        assertEquals(21L, snapshot.movementCount)
        assertEquals(21L, snapshot.item.balance)
        assertEquals(snapshot, execute(Movements(item)).stockSnapshot)

        execute(MoveStock(item, 1))
        execute(MoveStock(item, -1))
        val next = execute(Movements(item, page = 2))
        assertEquals(3, next.data.size)
        assertEquals(StockSnapshot(snapshot.item, 23), next.stockSnapshot)
        assertEquals(next.stockSnapshot, execute(Workspace("stockMovements", item, page = 2)).stockSnapshot)
        assertNull(execute(Workspace("stock")).stockSnapshot)
    }

    @Test fun batchSowingIsAtomicAndNeverDoubleChargesThePlant() {
        val item = execute(CreateItem("Seeds", "pcs")).data.single().id
        val second = execute(CreatePlant(site.id, first.strain)).data.single().id
        val batch = BatchPlants(site.id, listOf(first.id, second), "stage", stage = "sowing")
        fun balance() = (execute(GetItem(item)).data.single() as StockItem).balance
        assertEquals(422, save("seedLink", first.strainId, "item" to item).status)
        assertEquals(200, save("item", item, "kind" to "stockSeed", "minimum" to "1").status)
        assertEquals(200, save("seedLink", first.strainId, "item" to item).status)
        assertEquals("stockInUse", save("item", item, "kind" to "stockGeneral").error)
        execute(MoveStock(item, 1))
        assertEquals(200, save("newPlace", "", "name" to "Shelf").status)
        val shelf = panel("places").rows.single { it.name == "Shelf" }.id
        assertEquals(200, save("stockMove", item, "source" to UNASSIGNED_STOCK, "target" to shelf, "quantity" to "1").status)
        assertEquals("insufficientStock", execute(batch).error)
        assertEquals("1 pcs", panel("stockPlaces", item).rows.single { it.name == "Shelf" }.detail)
        assertEquals(1L, balance())
        assertEquals("planned", (execute(GetPlant(first.id)).data.single() as Plant).stage)
        execute(MoveStock(item, 1))
        assertTrue(execute(batch).status in 200..299)
        assertEquals(0L, balance())
        assertEquals("0 pcs", panel("stockPlaces", item).rows.single { it.name == "Shelf" }.detail)
        assertTrue(panel("stock").rows.single().warning)
        assertEquals("2 pcs", panel("stockReport").rows.single().detail)
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        assertEquals(201, execute(RecordStage(first.id, "sowing")).status)
        assertEquals(4, execute(Movements(item)).data.size)
    }

    @Test fun perPlantDeadlinesDoNotChangeTheDefaultOrDeleteOtherReminders() {
        assertEquals(422, save("rule", "growth", "days" to "7").status)
        assertEquals(200, save("rule", "growth", "days" to "7", "reminder" to "Check", "next" to "cutting").status)
        val stage = execute(RecordStage(first.id, "growth")).data.single() as Stage
        assertEquals(stage.startedAt + 7 * STAGE_DAY_MS, stage.stageDueAt)
        assertEquals("cutting", panel("lifecycle", first.id).fields.single().value)
        execute(AddReminder(first.id, "Visit", stage.startedAt + STAGE_DAY_MS))
        assertEquals(200, save("plantSettings", first.id, "days" to "10").status)
        assertEquals(2, execute(Reminders(first.id)).data.size)
        assertEquals("7", panel("rule", "growth").fields.single { it.key == "days" }.value)
        assertEquals(200, save("plantSettings", first.id, "mother" to "true").status)
        assertEquals("Visit", (execute(Reminders(first.id)).data.single() as Reminder).label)
        assertEquals("motherHeld", execute(RecordStage(first.id, "flowering")).error)
        assertEquals(200, save("cutting", first.id, "name" to "B").status)
        val child = panel("family", first.id).rows.single()
        assertEquals("cutting", child.badge)
        val mother = execute(GetPlant(first.id)).data.single() as Plant
        assertTrue(mother.stageIndefinite)
        assertNull(mother.stageDueAt)
        assertFalse(mother.sameReminderAsStage)
        assertEquals("Visit", mother.nextReminder)
        val cutting = execute(GetPlant(child.id)).data.single() as Plant
        assertTrue(cutting.stageIndefinite)
        assertNull(cutting.sownAt)
        assertNotNull(cutting.cuttingTakenAt)
        assertEquals(cutting.stageStartedAt, cutting.cuttingTakenAt)
        assertTrue(execute(Entries(child.id)).careActions.isEmpty())
        assertEquals(200, save("rule", "cutting", "watering" to "true").status)
        assertEquals(listOf("wateringPlain", "wateringWithFertilizer"), execute(Entries(child.id)).careActions)
        assertEquals(first.id, panel("family", child.id).rows.single().id)
        assertEquals("growth", panel("lifecycle", child.id).fields.single().value)
        assertEquals(200, save("lifecycle", child.id, "stage" to "growth").status)
        val grown = execute(GetPlant(child.id)).data.single() as Plant
        assertFalse(grown.stageIndefinite)
        assertEquals(cutting.cuttingTakenAt, grown.cuttingTakenAt)
        assertTrue(grown.sameReminderAsStage)
        assertEquals(200, save("plantSettings", first.id, "mother" to "false", "days" to "8").status)
        assertEquals(2, execute(Reminders(first.id)).data.size)
        assertEquals(200, save("lifecycle", first.id, "stage" to "flowering").status)
        assertEquals(1, execute(Reminders(first.id)).data.size)
    }


    @Test fun strainPlansInheritAndRespectManualDeadlines() {
        val key = "${first.strainId}:growth"
        assertEquals(200, save("rule", "growth", "days" to "7", "reminder" to "Default").status)
        assertEquals(200, save("strainRule", key, "days" to "9", "reminder" to "Rose").status)
        assertEquals(422, save("strainRule", key, "days" to "10000").status)
        assertEquals("9", panel("strainRule", key).fields.first().value)
        val second = execute(CreatePlant(site.id, "Lily")).data.single() as Plant
        assertEquals(200, execute(BatchPlants(site.id, listOf(first.id, second.id), "stage", stage = "growth")).status)
        fun current(id: String) = execute(GetPlant(id)).data.single() as Plant
        fun days(id: String) = panel("plantSettings", id).fields.single { it.key == "days" }.value
        assertEquals("9", days(first.id))
        assertEquals("7", days(second.id))
        assertEquals(200, save("strainRule", key, "days" to "0").status)
        assertEquals("9", days(first.id))
        execute(RecordStage(first.id, "flowering"))
        val indefinite = execute(RecordStage(first.id, "growth")).data.single() as Stage
        assertNull(indefinite.stageDueAt)
        assertEquals(200, save("strainRule", key, "days" to "").status)
        assertEquals("inheritedDays", panel("strainPlan", first.strainId).rows.single { it.label == "growth" }.badge)
        execute(RecordStage(first.id, "flowering"))
        val deadline = current(first.id).createdAt + STAGE_DAY_MS
        val manual = execute(RecordStage(first.id, "growth", dueAt = deadline, reminderLabel = "Manual")).data.single() as Stage
        assertEquals(deadline, manual.stageDueAt)
        execute(RecordStage(first.id, "flowering"))
        execute(RecordStage(first.id, "growth"))
        assertEquals("7", days(first.id))
    }

    @Test fun destinationsMoveOnlyNewTransitionsInsideTheSameSite() {
        val key = "${site.id}:growth"
        val target = panel("moveTargets", key).rows.single { it.label == "zone" }
        val other = localSites(SiteRequest.Create("West"), { false }, { path }, ::open).data.single()
        val wrong = target.id.replace(site.id, other.id)
        assertEquals("invalidLocation", execute(Workspace("moveTarget", wrong, save = true)).error)
        assertEquals(200, save("moveTarget", target.id).status)
        val second = execute(CreatePlant(site.id, "Lily")).data.single() as Plant
        fun current() = execute(GetPlant(second.id)).data.single() as Plant
        assertEquals(201, execute(RecordStage(second.id, "growth", startedAt = second.createdAt)).status)
        assertNull(current().room)
        execute(RecordStage(second.id, "flowering"))
        val stage = BatchPlants(site.id, listOf(first.id, second.id), "stage", stage = "growth")
        assertEquals(200, execute(stage).status)
        assertEquals("Room", current().room)
        assertEquals("Shelf", current().zone)
        open().use { assertEquals(2, ProfileDatabase(it).backupQueries.placements(0, 100).executeAsList().size) }
        val clear = panel("moveTargets", key).rows.first()
        assertEquals("keepLocation", clear.label)
        assertEquals(200, save("moveTarget", clear.id).status)
        assertEquals("Shelf", current().zone)
        assertEquals(200, execute(BatchPlants(site.id, listOf(second.id), "move", room = "Elsewhere")).status)
        execute(RecordStage(second.id, "flowering"))
        execute(RecordStage(second.id, "growth"))
        assertEquals("Elsewhere", current().room)
    }

    @Test fun overlappingPeriodsRespectExactTimesAndTheActualStageDeadline() {
        val start = 10L
        val plant = Timings("p", "flowering", start, start + 10 * STAGE_DAY_MS, 99, 2, null, null, "alternate", null, null)
        val periods = listOf(
            Fertilizer_period(1, "early", "flowering", "", "weeks", 0, 1),
            Fertilizer_period(2, "late", "flowering", "", "percent", 50, 60),
            Fertilizer_period(3, "tie", "flowering", "", "days", 5, null),
        )
        fun line(period: String?, value: Long) = Products("flowering", "item", value, period, "A", "ml", 10, 2)
        val products = listOf(line(null, 1), line("early", 2), line("late", 3))
        fun at(ms: Long) = plant.activeProducts(start + ms, products, periods)["item"]?.dose_milli
        assertNull(at(-1))
        assertEquals(2L, at(0))
        assertEquals(2L, at(5 * STAGE_DAY_MS - 1))
        assertEquals(3L, at(5 * STAGE_DAY_MS))
        assertEquals(4L, plant.activeProducts(start + 5 * STAGE_DAY_MS,
            products + line("tie", 4), periods).getValue("item").dose_milli)
        assertEquals(2L, at(6 * STAGE_DAY_MS))
        assertEquals(1L, at(7 * STAGE_DAY_MS))
        assertEquals(1L, at(8 * STAGE_DAY_MS - 1))
        assertNull(at(8 * STAGE_DAY_MS))
        assertTrue(plant.flushing(start + 8 * STAGE_DAY_MS))
        assertFalse(plant.copy(flush_days = 0).flushing(start + 10 * STAGE_DAY_MS))
        val held = plant.copy(mother = 1)
        assertFalse(held.flushing(start + 200 * STAGE_DAY_MS))
        assertEquals(2L, held.activeProducts(start + 5 * STAGE_DAY_MS, products, periods).getValue("item").dose_milli)
    }

    @Test fun flushOverridesApplyPerStrainAndCloseStaleSingleAndBatchForms() {
        val second = execute(CreatePlant(site.id, "Lily")).data.single() as Plant
        assertEquals(200, save("rule", "flowering", "days" to "30", "reminder" to "Check").status)
        val ids = listOf(first.id, second.id)
        assertEquals(200, execute(BatchPlants(site.id, ids, "stage", stage = "flowering")).status)
        val batch = Workspace("wateringWithFertilizer", site.id, plantIds = ids)
        assertEquals(200, execute(batch).status)
        val care = AddEntry(first.id, "", care = LocalCare(idForRecord(), "wateringWithFertilizer", "Water", "1"))
        assertEquals(200, save("plantSettings", first.id, "days" to "12").status)
        assertEquals("wateringFlush", execute(Entries(first.id)).wateringWarning)
        assertEquals("stageCareUnavailable", execute(care).error)
        assertEquals("batchCareIneligible", execute(batch).error)
        val list = execute(Plants(site.id)).data.filterIsInstance<Plant>().associateBy { it.id }
        assertFalse("wateringWithFertilizer" in list.getValue(first.id).careActions)
        assertTrue("wateringWithFertilizer" in list.getValue(second.id).careActions)
        val key = "${first.strainId}:flowering"
        assertEquals("invalidFlush", save("strainRule", key, "flushDays" to "-1").error)
        assertEquals(200, save("strainRule", key, "flushDays" to "0").status)
        assertEquals(200, execute(batch).status)
        assertEquals(201, execute(care).status)
        assertEquals(200, save("strainRule", key, "flushDays" to "").status)
        assertEquals(200, save("wateringSettings", "", "mode" to "fertilizer").status)
        val duringFlush = execute(Entries(first.id))
        assertEquals("wateringFlush", duringFlush.wateringWarning)
        assertEquals("wateringPlain", duringFlush.wateringPreferred)
        assertTrue(duringFlush.wateringHint.isEmpty())
        assertEquals(201, execute(care).status)
        assertEquals(1, execute(Entries(first.id)).data.size)
        assertEquals(200, save("plantSettings", first.id, "days" to "0").status)
        assertTrue("wateringWithFertilizer" in execute(Entries(first.id)).careActions)
    }

    @Test fun periodsCheckBoundsAndDosesPerPlantEvenWithinTheSameStage() {
        val second = execute(CreatePlant(site.id, "Lily")).data.single().id
        val ids = listOf(first.id, second)
        execute(BatchPlants(site.id, ids, "stage", stage = "growth"))
        save("plantSettings", first.id, "days" to "7", "reminder" to "Inspect")
        fun add(start: String, end: String) = save("newFertilizerPeriod", "growth",
            "unit" to "percent", "start" to start, "end" to end)
        assertEquals("invalidFertilizerPeriod", add("-1", "50").error)
        assertEquals("invalidFertilizerPeriod", add("50", "50").error)
        assertEquals("invalidFertilizerPeriod", add("0", "101").error)
        assertEquals(200, add("0", "100").status)
        val period = panel("wateringProducts", "growth").rows.single { it.screen == "fertilizerPeriod" }
        val stock = execute(CreateItem("Blend", "ml", 2)).data.single().id
        save("item", stock, "kind" to "stockFertilizer")
        execute(MoveStock(stock, 500))
        fun dose(id: String, value: String) = save("newWateringProduct", id, "dose" to value, "product" to stock)
        assertEquals(200, dose("growth", "0.5").status)
        assertEquals(200, dose(period.id, "1").status)
        fun doseFor(plant: String) = execute(Entries(plant)).wateringProducts.single().quantity
        assertEquals("1", doseFor(first.id))
        assertEquals("0.5", doseFor(second))
        val batch = execute(Workspace("wateringWithFertilizer", site.id, plantIds = ids)).panel!!
        assertTrue(batch.rows.any { it.label == "wateringMixed" })
        assertFalse(batch.fields.any { it.key == "dose:$stock" })
        assertEquals(200, save(period.screen, period.id, "remove" to "true").status)
        assertEquals("0.5", doseFor(first.id))
        assertEquals("fertilizerPeriodChanged", execute(Workspace(period.screen, period.id)).error)
    }

    @Test fun wateringDefaultsFollowStockAndCanBePausedOrDetachedWithoutRewritingHistory() {
        val stock = execute(CreateItem("Blend", "ml", 3)).data.single().id
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        fun journal() = execute(Entries(first.id))
        fun link(dose: String) = save("newWateringProduct", "growth", "product" to stock, "dose" to dose)
        assertEquals(422, link("1").status)
        assertEquals(200, save("item", stock, "kind" to "stockFertilizer").status)
        assertEquals(422, link("0.0001").status)
        assertEquals(422, save("rule", "growth", "waterLiters" to "1000001").status)
        assertEquals(200, save("rule", "growth", "waterLiters" to "1,50").status)
        assertEquals(200, link("0,25").status)
        assertEquals(422, link("0.5").status)
        assertEquals("wateringStockMissing", journal().wateringWarning)
        assertTrue(journal().wateringProducts.isEmpty())
        assertEquals("wateringProductLinked", save("item", stock, "kind" to "stockGeneral").error)
        execute(MoveStock(stock, 1000))
        val defaults = journal()
        assertEquals("1.5", defaults.waterLiters)
        assertEquals(listOf(LocalSupply(stock, "0.25", true)), defaults.wateringProducts)
        assertTrue(defaults.wateringWarning.isEmpty())
        val care = LocalCare(idForRecord(), "wateringWithFertilizer", "Water", "2",
            supplies = listOf(defaults.wateringProducts.single().copy(quantity = "0,4")))
        assertEquals(201, execute(AddEntry(first.id, "", care = care)).status)
        assertEquals(200L, (execute(GetItem(stock)).data.single() as StockItem).balance)
        assertEquals(defaults.wateringProducts, journal().wateringProducts)
        assertEquals(200, save("rule", "growth", "watering" to "false").status)
        assertTrue(journal().wateringProducts.isEmpty() && journal().waterLiters.isEmpty())
        val row = panel("wateringProducts", "growth").rows.single { it.screen == "wateringProduct" }
        assertEquals(200, save(row.screen, row.id, "dose" to "0.1").status)
        assertEquals(200, save("rule", "growth", "watering" to "true").status)
        assertEquals("0.1", journal().wateringProducts.single().quantity)
        assertEquals(200, save(row.screen, row.id, "remove" to "true").status)
        assertEquals(200, save("item", stock, "kind" to "stockGeneral").status)
        assertTrue(journal().wateringProducts.isEmpty())
        assertEquals("0.4", (journal().data.single() as JournalEntry).care!!.supplies.single().quantity)
    }

    @Test fun batchOnlySuggestsSharedDosesAndRollsBackIfAnotherProductRunsOut() {
        val other = execute(CreatePlant(site.id, "Lily")).data.single().id
        val ids = listOf(first.id, other)
        execute(RecordStage(first.id, "growth"))
        execute(RecordStage(other, "flowering"))
        val items = listOf("A", "B").map {
            val item = execute(CreateItem(it, "ml", 3)).data.single().id
            assertEquals(200, save("item", item, "kind" to "stockFertilizer").status)
            execute(MoveStock(item, 1000))
            item
        }
        val (a, b) = items
        for (stage in listOf("growth", "flowering")) {
            assertEquals(200, save("rule", stage, "waterLiters" to if (stage == "growth") "1" else "2").status)
            for (item in items) {
                val dose = if (item == b && stage == "growth") "0.6" else "0.25"
                assertEquals(200, save("newWateringProduct", stage, "product" to item, "dose" to dose).status)
            }
        }
        val request = Workspace("wateringWithFertilizer", site.id, plantIds = ids)
        fun fields() = execute(request).panel!!.fields.associate { it.key to it.value }
        val mixed = fields()
        assertEquals("", mixed["detail"])
        assertEquals("0.25", mixed["dose:$a"])
        assertFalse("dose:$b" in mixed)
        assertEquals(201, execute(RecordStage(other, "growth")).status)
        val same = fields() + ("caption" to "Water")
        assertEquals("1", same["detail"])
        fun submit(values: Map<String, String>) = execute(request.copy(save = true, values = values))
        assertEquals("insufficientStock", submit(same).error)
        fun balance(item: String) = (execute(GetItem(item)).data.single() as StockItem).balance
        assertTrue(items.all { balance(it) == 1000L })
        assertTrue(ids.all { execute(Entries(it)).data.isEmpty() })
        assertEquals("wateringProductRequired", submit(same + mapOf("dose:$b" to "", "dose:$a" to "")).error)
        assertEquals(200, submit(same + mapOf("detail" to "1,5", "dose:$b" to "", "dose:$a" to "0,2")).status)
        assertEquals(400L, balance(a))
        assertEquals(1000L, balance(b))
        assertEquals(same, fields() + ("caption" to "Water"))
    }

    @Test fun careTypeMergeKeepsHistoryAndRedirectsFormerNamesUntilRecreatedOrRemoved() {
        assertEquals(201, execute(RecordStage(first.id, "growth")).status)
        fun add(name: String): String {
            assertEquals(200, save("newCareType", "", "name" to name).status)
            return panel("careTypes").rows.single { it.name == name }.id
        }
        val old = add("Check")
        val kept = add("Inspection")
        val last = add("Review")
        val batch = Workspace("maintenance", site.id, plantIds = listOf(first.id))
        fun record(type: String, detail: String) {
            val values = execute(batch).panel!!.fields.associate { it.key to it.value } +
                mapOf("caption" to "Care", "detail" to detail) + if (type.isEmpty()) emptyMap() else mapOf("type" to type)
            assertEquals(200, execute(batch.copy(save = true, values = values)).status)
        }
        fun history() = execute(Entries(first.id)).data.map { (it as JournalEntry).care!!.detail }.sorted()
        record(old, "")
        val link = panel("careType", old).rows.single { it.screen == "mergeCareType" }
        val toKeep = execute(Workspace(link.screen, link.id, search = "INSPECT")).panel!!.rows.single()
        val merge = panel(toKeep.screen, toKeep.id)
        assertEquals("confirmCareTypeMerge", merge.title)
        assertEquals("Inspection", merge.rows.single { it.label == "careTypeKeep" }.name)
        assertEquals(3, panel("careTypes").rows.count { it.screen == "careType" })
        assertEquals(200, save(toKeep.screen, toKeep.id).status)
        assertEquals(200, save("retireCareType", "$kept:$last").status)
        assertEquals(listOf(last), execute(batch).panel!!.fields.single { it.key == "type" }.options.map { it.value })
        record("", "CHECK")
        assertEquals(listOf("Check", "Review"), history())
        assertEquals("careTypeMerged", save("careType", last, "name" to "Check").error)
        add("Check")
        record("", "Check")
        val deletion = panel("careType", last).rows.single { it.screen == "retireCareType" }
        assertEquals(200, save(deletion.screen, deletion.id).status)
        record("", "Inspection")
        assertEquals(listOf("Check", "Check", "Inspection", "Review"), history())
    }

    @Test fun careTypeCleanupRejectsStaleAndForeignTargets() {
        for (name in listOf("Check", "Review")) save("newCareType", "", "name" to name)
        val (a, b) = panel("careTypes").rows.filter { it.screen == "careType" }.map { it.id }
        save("newEventType", "", "name" to "Check")
        val event = panel("eventTypes").rows.single { it.screen == "eventType" }.id
        fun confirm(key: String) = execute(Workspace("retireCareType", key, save = true)).status
        assertEquals(422, confirm("$a:$a"))
        assertEquals(404, confirm("$a:$event"))
        assertEquals(404, confirm(event))
        assertEquals(200, save("careType", b, "name" to "Audit").status)
        assertEquals(404, confirm("$a:$b"))
        assertEquals(404, confirm(b))
        assertEquals(listOf("Audit", "Check"), panel("careTypes").rows.filter { it.screen == "careType" }.map { it.name })
    }

    @Test fun groupCareUsesExactUnitsAndRollsBackOnTheLastPlant() {
        val stock = execute(CreateItem("Local stock", "ml", 2)).data.single().id
        val second = execute(CreatePlant(site.id, first.strain)).data.single().id
        val ids = listOf(first.id, second)
        val query = Workspace("wateringWithFertilizer", site.id, plantIds = ids)
        assertEquals("batchCareIneligible", execute(query).error)
        assertEquals(200, execute(BatchPlants(site.id, ids, "stage", stage = "growth")).status)
        assertTrue(execute(query).panel!!.fields.isEmpty())
        assertEquals(200, save("item", stock, "kind" to "stockFertilizer").status)
        execute(MoveStock(stock, 125))
        val submit = query.copy(save = true, values = mapOf("product" to stock, "dose" to "0,5",
            "detail" to "1.5", "caption" to "Watering", "note" to "Checked"))
        assertEquals("insufficientStock", execute(submit).error)
        assertEquals(125L, (execute(GetItem(stock)).data.single() as StockItem).balance)
        assertTrue(panel("journal", site.id).rows.isEmpty())
        execute(MoveStock(stock, 25))
        assertEquals(200, execute(submit).status)
        assertEquals(0L, (execute(GetItem(stock)).data.single() as StockItem).balance)
        assertEquals(2, panel("journal", site.id).rows.count { "0.75 ml" in it.detail })
        assertEquals(200, save("newCareType", "", "name" to "Inspection").status)
        val type = panel("careTypes").rows.single { it.screen == "careType" }.id
        val action = query.copy(screen = "maintenance", save = true, values = mapOf(
            "type" to type, "detail" to "", "caption" to "Care", "note" to ""))
        assertEquals(200, execute(action).status)
        assertEquals(2, panel("journal", site.id).rows.count { "Inspection" in it.detail })
        assertEquals("batchChanged", execute(action.copy(plantIds = listOf(first.id, first.id))).error)
        assertEquals("batchChanged", execute(action.copy(id = "missing")).error)
    }

    @Test fun directPotChangesPreserveTheCycleAndSubstrateAndUseTheChosenShelf() {
        val plant = first.id
        fun detail() = execute(GetPlant(plant)).data.single() as Plant
        fun pots() = panel("plantPots", plant).rows
        fun submit(row: Row, vararg fields: Pair<String, String>) = execute(
            Workspace(row.screen, row.id, save = true, values = mapOf("confirm" to "true") + fields),
        )
        assertFalse(detail().canManagePot)
        assertEquals(422, execute(Workspace("plantPots", plant)).status)
        execute(RecordStage(plant, "growth"))
        val stages = execute(Stages(plant)).data
        assertTrue(detail().canManagePot)
        assertNull(detail().currentPot)
        assertEquals("potSetupHint", pots().single().label)
        val mix = execute(CreateItem("Mix", "L")).data.single().id
        save("item", mix, "kind" to "stockSoil")
        val preset = panel("stageSubstrates", "growth").rows.single { it.screen == "stageSubstrate" }
        assertEquals(200, save(preset.screen, preset.id, "quantity" to "3").status)
        val pot = execute(CreateItem("Clay", "pc")).data.single().id
        save("item", pot, "kind" to "stockPot")
        save("potCapacity", pot, "liters" to "1.25")
        execute(MoveStock(pot, 3))
        save("newPlace", "", "name" to "Shelf")
        val shelf = panel("places").rows.single { it.name == "Shelf" }.id
        fun onShelf() = panel("stockPlaces", pot).rows.single { it.name == "Shelf" }.detail
        assertEquals(200, save("stockMove", pot, "source" to UNASSIGNED_STOCK, "target" to shelf, "quantity" to "2").status)
        assertEquals(2, pots().size)
        val pick = execute(Workspace("plantPots", plant, search = "SHELF")).panel!!.rows.single()
        assertTrue(pick.detail.contains("Shelf"))
        assertEquals(422, save(pick.screen, pick.id).status)
        assertEquals(422, submit(pick, "stage" to "flowering").status)
        assertEquals(200, submit(pick).status)
        assertEquals("repotChanged", submit(pick).error)
        assertEquals("1 pc", onShelf())
        assertEquals("Clay · 1.25 L", detail().currentPot)
        assertEquals("serverTypeContainer", (execute(Entries(plant)).data.single() as JournalEntry).journalTitleKey)
        val second = execute(CreatePlant(site.id, "Rose", "B")).data.single().id
        val cards = execute(Plants(site.id)).data.filterIsInstance<Plant>().associateBy { it.id }
        assertEquals(detail(), cards[plant])
        assertNull(cards.getValue(second).currentPot)
        assertFalse(cards.getValue(second).canManagePot)
        val edited = execute(UpdatePlant(plant, "New name", "Room", "Shelf")).data.single() as Plant
        assertEquals(detail().currentPot, edited.currentPot)
        assertTrue(edited.canManagePot)
        val other = pots().single { it.badge == "stockUnassigned" }
        assertTrue(panel(other.screen, other.id).fields.single { it.key == "previous" }.required)
        assertEquals(422, submit(other, "previous" to "").status)
        assertEquals("1 pc", onShelf())
        assertEquals(200, submit(other, "previous" to "return").status)
        assertEquals("2 pc", onShelf())
        assertEquals(200, submit(pots().single { it.label == "serverTakePot" }, "previous" to "discard").status)
        assertEquals(200, submit(pots().single { it.label == "serverReturnPot" }).status)
        assertNull(detail().currentPot)
        assertEquals("2 pc", onShelf())
        assertEquals(2L, (execute(GetItem(pot)).data.single() as StockItem).balance)
        assertTrue(execute(Movements(mix)).data.isEmpty())
        assertEquals(4, execute(Entries(plant)).data.size)
        assertEquals(stages, execute(Stages(plant)).data)
    }

    @Test fun archivedPlantRetainsItsPotWithoutOfferingAChangeFromTheRecord() {
        val plant = first.id
        val pot = execute(CreateItem("Clay", "pc")).data.single().id
        save("item", pot, "kind" to "stockPot")
        save("potCapacity", pot, "liters" to "2")
        execute(MoveStock(pot, 1))
        execute(RecordStage(plant, "growth"))
        val pick = panel("plantPots", plant).rows.single()
        assertEquals(200, save(pick.screen, pick.id, "confirm" to "true").status)
        val pending = panel("plantPots", plant).rows.single { it.label == "serverReturnPot" }
        assertEquals(201, execute(RecordStage(plant, "archived")).status)
        val detail = execute(GetPlant(plant)).data.single() as Plant
        assertEquals("Clay · 2 L", detail.currentPot)
        assertFalse(detail.canManagePot)
        assertEquals(422, execute(Workspace("plantPots", plant)).status)
        assertEquals(409, execute(Workspace(pending.screen, pending.id, save = true, values = mapOf("confirm" to "true"))).status)
        assertEquals(0L, (execute(GetItem(pot)).data.single() as StockItem).balance)
    }

    @Test fun directPotPickerSearchesPastTheRepotListAndRejectsStaleChoices() {
        val plant = first.id
        execute(RecordStage(plant, "growth"))
        val model = open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transactionWithResult {
                (100..200).map { number ->
                    idForRecord().also { id ->
                        db.recordsQueries.insertItem(id, "Clay $number", "pc", 0, 1000)
                        db.recordsQueries.setBalance(1, id)
                        db.workspaceQueries.saveItem(id, "stockPot", null, 0)
                        db.repottingQueries.setCapacity(1000, id)
                    }
                }.last()
            }
        }
        val listing = Workspace("plantPots", plant)
        assertTrue(execute(listing).hasNext)
        val result = execute(listing.copy(page = 6))
        assertFalse(result.hasNext)
        val last = result.panel!!.rows.single()
        assertEquals("Clay 200", last.name)
        assertEquals(last, execute(listing.copy(search = "200")).panel!!.rows.single())
        assertEquals("noMatchingPots", execute(listing.copy(search = "zzz")).panel!!.rows.single().label)
        fun select() = execute(listing.copy(search = "200")).panel!!.rows.single().let {
            Workspace(it.screen, it.id, save = true, values = mapOf("confirm" to "true"))
        }
        val resized = select()
        save("potCapacity", model, "liters" to "2")
        assertEquals("potStockChanged", execute(resized).error)
        val empty = select()
        execute(MoveStock(model, -1))
        assertEquals("potStockChanged", execute(empty).error)
        val stale = panel("plantPots", plant).rows.first()
        execute(RecordStage(plant, "flowering"))
        assertEquals("repotChanged", execute(Workspace(stale.screen, stale.id)).error)
        assertTrue(execute(Entries(plant)).data.isEmpty())
    }

    @Test fun repottingReturnsTheOriginalPotToItsSourceAndNeverSpendsTwice() {
        val plant = first.id
        fun route() = panel("lifecycle", plant).rows.single { it.screen == "repot" }.id
        fun balance(item: String) = (execute(GetItem(item)).data.single() as StockItem).balance
        fun current() = panel("plant", plant).rows.singleOrNull { it.label == "currentPot" }?.name
        assertTrue(panel("plant", plant).rows.none { it.screen == "repot" })
        execute(RecordStage(plant, "growth"))
        save("newPlace", "", "name" to "Shelf")
        val shelf = panel("places").rows.single { it.name == "Shelf" }.id
        val pot = execute(CreateItem("Clay", "pc", 0)).data.single().id
        val soil = execute(CreateItem("Mix", "L", 2)).data.single().id
        assertEquals("potWhole", save("item", soil, "kind" to "stockPot").error)
        assertEquals(200, save("item", soil, "kind" to "stockSoil").status)
        assertEquals(200, save("item", pot, "kind" to "stockPot", "location" to shelf).status)
        execute(MoveStock(pot, 2))
        execute(MoveStock(soil, 200))
        assertEquals("invalidQuantity", save("potCapacity", pot, "liters" to "0").error)
        assertEquals(200, save("potCapacity", pot, "liters" to "1,25").status)
        val start = route()
        fun repot(key: String, vararg fields: Pair<String, String>) =
            save("repot", key, "caption" to "Repot", *fields)
        assertEquals("substratePair", repot(start, "soil" to soil).error)
        assertEquals(422, repot(start, "pot" to soil).status)
        assertEquals(200, repot(start, "pot" to pot).status)
        assertEquals("repotChanged", execute(Workspace("repot", start, save = true)).error)
        assertEquals(1L, balance(pot))
        assertEquals("repotLinked", save("item", pot, "kind" to "stockGeneral").error)
        assertEquals(200, save("item", pot, "location" to "").status)
        assertEquals("1.25", panel("potCapacity", pot).fields.single().value)
        save("potCapacity", pot, "liters" to "2")
        assertEquals("Clay · 1.25 L", current())
        val next = route()
        assertEquals("repotDisposition", repot(next, "pot" to pot).error)
        val preset = panel("stageSubstrates", "growth").rows.single { it.screen == "stageSubstrate" }
        assertEquals(200, save(preset.screen, preset.id, "quantity" to "2,25").status)
        assertEquals("repotLinked", save("item", soil, "kind" to "stockGeneral").error)
        assertEquals("2.25", panel("repot", next).fields.single { it.key == "soil:$soil" }.value)
        assertEquals("insufficientStock", repot(next, "pot" to pot, "previous" to "return", "stage" to "flowering").error)
        assertEquals(2, execute(Movements(pot)).data.size)
        assertEquals(1, execute(Entries(plant)).data.size)
        assertEquals("growth", (execute(GetPlant(plant)).data.single() as Plant).stage)
        assertEquals(200, repot(next, "pot" to pot, "previous" to "return", "stage" to "flowering",
            "soil:$soil" to "0,75").status)
        assertEquals(125L, balance(soil))
        val journal = execute(Entries(plant)).data.filterIsInstance<JournalEntry>()
        assertEquals("journalRepot", journal.single { it.note.contains("Mix") }.journalTitleKey)
        assertEquals("Clay · 2 L", current())
        assertEquals("1 pc", panel("stockPlaces", pot).rows.single { it.name == "Shelf" }.detail)
        assertEquals(1L, balance(pot))
        assertEquals("flowering", (execute(GetPlant(plant)).data.single() as Plant).stage)
        assertEquals(200, repot(route(), "pot" to pot, "previous" to "discard").status)
        assertEquals(0L, balance(pot))
        assertEquals(200, repot(route(), "pot" to "remove", "previous" to "return").status)
        assertNull(current())
        assertEquals(1L, balance(pot))
        for (item in listOf(pot, soil)) {
            val rows = panel("stockWithdrawals", "all:$item").rows.filter { it.label == "repot" }
            assertEquals(if (item == pot) 3 else 1, rows.size)
            assertTrue(rows.all { it.detail.contains(plant.take(8)) })
        }
        assertEquals(200, save(preset.screen, preset.id, "quantity" to "").status)
        assertEquals(200, save("item", soil, "kind" to "stockGeneral").status)
    }

    @Test fun afterHarvestOnlyTheRemainingPotCanBeReturned() {
        val plant = first.id
        val pot = execute(CreateItem("Clay", "pc", 0)).data.single().id
        save("item", pot, "kind" to "stockPot")
        execute(MoveStock(pot, 1))
        execute(RecordStage(plant, "growth"))
        fun rows() = panel("plant", plant).rows
        val old = rows().single { it.screen == "repot" }
        assertEquals(422, save(old.screen, old.id, "caption" to "Repot", "pot" to pot).status)
        save("potCapacity", pot, "liters" to "1")
        assertEquals(200, save(old.screen, old.id, "caption" to "Repot", "pot" to pot).status)
        execute(RecordStage(plant, "hanging_drying"))
        assertTrue(rows().none { it.screen == "repot" })
        val back = rows().single { it.screen == "returnPot" }
        assertTrue((execute(GetPlant(plant)).data.single() as Plant).canManagePot)
        val picker = panel("plantPots", plant)
        assertFalse(picker.searchable)
        assertEquals("serverReturnPot", picker.rows.single().label)
        assertEquals(422, execute(Workspace("repot", back.id)).status)
        assertEquals(200, save(back.screen, back.id).status)
        assertEquals("repotChanged", execute(Workspace(back.screen, back.id, save = true)).error)
        assertEquals(1L, (execute(GetItem(pot)).data.single() as StockItem).balance)
        assertTrue(rows().none { it.label == "currentPot" || it.screen == "returnPot" })
        assertFalse((execute(GetPlant(plant)).data.single() as Plant).canManagePot)
    }

    @Test fun motherCanUseSubstrateWithoutChangingTheCycleOrReturningHerPot() {
        execute(RecordStage(first.id, "growth"))
        assertEquals(200, save("plantSettings", first.id, "mother" to "true").status)
        val item = execute(CreateItem("Mix", "L", 3)).data.single().id
        save("item", item, "kind" to "stockSoil")
        execute(MoveStock(item, 1000))
        val row = panel("lifecycle", first.id).rows.single { it.screen == "repot" }
        assertTrue(panel(row.screen, row.id).fields.none { it.key == "stage" })
        val values = arrayOf("caption" to "Mix", "soil" to item, "quantity" to "0.5")
        assertEquals(422, save(row.screen, row.id, *values, "stage" to "flowering").status)
        assertEquals(200, save(row.screen, row.id, *values).status)
        assertEquals(500L, (execute(GetItem(item)).data.single() as StockItem).balance)
        assertEquals("repotChanged", execute(Workspace(row.screen, row.id)).error)
    }

    @Test fun siteNavigationAndTemplatesResolveCurrentLocationOnce() {
        assertEquals(200, save("newTemplate", "", "name" to "Note", "body" to "{plant}\n{strain} · {room} / {zone}").status)
        assertEquals("workspaceDuplicate", save("newTemplate", "", "name" to "note", "body" to "X").error)
        val template = panel("templates").rows.single { it.screen == "template" }
        assertEquals(200, save("useTemplate", first.id, "template" to template.id, "note" to "OK").status)
        assertEquals("A\nRose · Room / Shelf\nOK", panel("journal", site.id).rows.single().detail)
        val room = panel("locations", site.id).rows.single { it.screen == "room" }
        val zone = panel("room", room.id).rows.single { it.screen == "zone" }
        assertEquals(first.id, panel("zone", zone.id).rows.single { it.screen == "plant" }.id)
        assertEquals("locationTaken", save("newRoom", site.id, "name" to "room").error)
        assertEquals(200, save("newZone", room.id, "name" to "South").status)
        assertEquals(2, panel("room", room.id).rows.count { it.screen == "zone" })
        assertEquals(422, execute(Workspace("home", save = true)).status)
        assertEquals(422, execute(Workspace("room", room.id, page = 0)).status)
        assertEquals(404, execute(Workspace("site", first.id)).status)
    }
}

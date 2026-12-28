package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WorkspaceTemplateTest {
    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, path, check).execute(request)
    }
    private val site = localSites(SiteRequest.Create("East"), { false }, { path }, ::open).data.single()
    private fun panel(screen: String, id: String = "") = assertNotNull(execute(Workspace(screen, id)).panel, screen)
    private fun save(screen: String, id: String, vararg fields: Pair<String, String>) =
        execute(Workspace(screen, id, save = true, values = mapOf(*fields)))
    private fun template(text: String): String {
        assertEquals(200, save("newTemplate", "", "name" to "Status", "body" to text).status)
        return panel("templates").rows.single { it.screen == "template" }.id
    }

    @AfterTest fun cleanUp() { root.toFile().deleteRecursively() }

    @Test fun previewReadsCurrentDataAndNeverExpandsInsertedText() {
        val traits = StrainTraits("hybrid", "regular", isTriploid = true, cbd = "7%", lineage = "A × B")
        assertEquals(201, execute(SaveStrain("Rose", traits)).status)
        val plant = execute(CreatePlant(site.id, "Rose", "{zone}", "North", "Shelf")).data.single() as Plant
        val preset = template("{plant} {ref} · {location}\n{strain} {genetics} {seedType} {triploid}/{f1} {cbd} {parents} {future}")
        val link = panel("useTemplate", plant.id).rows.single { it.screen == "templatePreviews" }
        val text = "{zone} #${plant.id.take(8)} · East › North › Shelf\nRose hybrid regular true/false 7% A × B {future}"
        assertEquals(text, panel(link.screen, link.id).rows.single { it.name == "Status" }.detail)
        assertTrue(execute(Entries(plant.id)).data.isEmpty())
        assertEquals(200, execute(UpdatePlant(plant.id, "{zone}", "South")).status)
        assertEquals(200, save("useTemplate", plant.id, "template" to preset, "type" to "", "note" to "Done").status)
        assertEquals(text.replace("North › Shelf", "South") + "\nDone", panel("plantHistory", plant.id).rows.single().detail)
    }

    @Test fun lastActionIsPlantScopedAndInlineEventAndNoteAreNotDuplicated() {
        val plant = execute(CreatePlant(site.id, "Rose")).data.single().id
        val other = execute(CreatePlant(site.id, "Rose")).data.single().id
        assertEquals(200, execute(BatchPlants(site.id, listOf(plant, other), "stage", stage = "growth")).status)
        val care = LocalCare(idForRecord(), "wateringWithFertilizer", "Water", "1.5")
        assertEquals(201, execute(AddEntry(plant, "", 1_704_067_200_000L, care)).status)
        assertEquals(201, execute(AddEntry(other, "", care = LocalCare(idForRecord(), "maintenance", "Care", "Check"))).status)
        assertEquals(201, execute(AddEntry(plant, "Later comment")).status)
        val preset = template("{event} · {actionDate} {actionName} {liters} {fertilizer} [{maintenance}] {note}")
        assertEquals(200, save("newEventType", "", "name" to "Review").status)
        val event = panel("eventTypes").rows.single { it.screen == "eventType" }.id
        assertEquals(200, save("useTemplate", plant, "template" to preset, "type" to event, "note" to "{plant}").status)
        assertTrue(panel("plantHistory", plant).rows.any { it.detail == "Review · 2024-01-01 Water 1.5 true [] {plant}" })
    }

    @Test fun removingCatalogChoicesRequiresConfirmationAndLeavesExistingEntriesIntact() {
        val plant = execute(CreatePlant(site.id, "Rose")).data.single().id
        val preset = template("{event} recorded")
        assertEquals(200, save("newEventType", "", "name" to "Visit").status)
        val event = panel("eventTypes").rows.single { it.screen == "eventType" }.id
        assertEquals(200, save("useTemplate", plant, "template" to preset, "type" to event, "note" to "").status)
        assertEquals(404, save("deleteTemplate", event, "confirm" to "true").status)
        for ((key, id) in listOf("template" to preset, "eventType" to event)) {
            val remove = panel(key, id).rows.single { it.screen.startsWith("delete") }
            assertEquals(422, save(remove.screen, id, "confirm" to "false").status)
            assertEquals(200, save(remove.screen, id, "confirm" to "true").status)
            assertEquals(404, execute(Workspace(key, id)).status)
        }
        assertEquals("Visit recorded", panel("plantHistory", plant).rows.single().detail)
    }

    @Test fun everyDocumentedVariableResolvesEvenWhenOptionalValuesAreUnavailable() {
        val plant = execute(CreatePlant(site.id, "Rose")).data.single().id
        val tokens = panel("newTemplate").rows.joinToString(" ") { it.detail }
        assertTrue("{actionName}" in tokens && "{nextReminder}" in tokens && "{date}" in tokens)
        template(tokens)
        val preview = panel("templatePreviews", plant).rows.single { it.name == "Status" }
        assertFalse(preview.warning)
        assertFalse("{" in preview.detail)
        assertTrue("Rose" in preview.detail && "East" in preview.detail)
    }

    @Test fun oversizedExpansionNeverPersistsPartialText() {
        val plant = execute(CreatePlant(site.id, "Rose")).data.single().id
        val preset = template("{note}".repeat(200))
        val response = save("useTemplate", plant, "template" to preset, "type" to "", "note" to "x".repeat(2000))
        assertEquals("templateTooLong", response.error)
        assertTrue(execute(Entries(plant)).data.isEmpty())
    }
}

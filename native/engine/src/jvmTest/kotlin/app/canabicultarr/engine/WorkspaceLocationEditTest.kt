package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WorkspaceLocationEditTest {
    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, path, check).execute(request)
    }
    private fun site(name: String) = localSites(SiteRequest.Create(name), { false }, { path }, ::open).data.single()
    private fun rows(screen: String, id: String, term: String = "") =
        assertNotNull(execute(Workspace(screen, id, search = term)).panel).rows
    private fun save(screen: String, id: String, name: String) =
        execute(Workspace(screen, id, save = true, values = mapOf("name" to name)))
    private fun placements() = open().use { ProfileDatabase(it).backupQueries.placements(0, 100).executeAsList() }

    private val east = site("East")
    private val plant = execute(CreatePlant(east.id, "Rose", "A", "North", "Shelf")).data.single() as Plant
    private val room = rows("locations", east.id).single { it.screen == "room" }
    private val zone = rows("room", room.id).single { it.screen == "zone" }

    @AfterTest fun cleanUp() { root.toFile().deleteRecursively() }

    @Test fun locationCountsAndUpcomingActionsFollowTheLatestPlacementWithinOneSite() {
        val west = site("West")
        execute(CreatePlant(west.id, "Rose", "Foreign", "North", "Shelf"))
        val other = execute(CreatePlant(east.id, "Iris", "B", "South", "Shelf")).data.single()
        val mature = execute(CreatePlant(east.id, "Iris", "C", "North")).data.single()
        val archived = execute(CreatePlant(east.id, "Iris", "D")).data.single()
        val waiting = execute(CreatePlant(east.id, "Lily", "E", "North", "Shelf")).data.single()
        assertEquals(201, execute(RecordStage(plant.id, "growth")).status)
        open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                insertStage(idForRecord(), mature.id, "maturation", mature.createdAt + 1, mature.createdAt + 1)
                insertStage(idForRecord(), archived.id, "archived", archived.createdAt + 1, archived.createdAt + 1)
                insertReminder(idForRecord(), plant.id, "Next", 2, 1)
                insertReminder(idForRecord(), plant.id, "=Inspect", 1, 1)
                insertReminder(idForRecord(), archived.id, "Hidden", 1, 1)
                insertReminder(idForRecord(), waiting.id, "Later", 4102444800000, 1)
            }
        }
        val link = rows("overview", east.id).single { it.screen == "locationReport" }
        assertEquals(PlantCounts(5, 1, 2, 1, 1, 1), link.locationCounts)
        val groups = rows(link.screen, link.id)
        assertEquals(listOf("North › Shelf", "North", "South › Shelf", "East"), groups.map { it.name })
        assertEquals(listOf("zone", "noZone", "zone", "siteLevel"), groups.map { it.label })
        assertEquals(PlantCounts(2, 1, 1, 1, 0, 0), groups.first().locationCounts)
        assertEquals(groups.first(), rows(link.screen, link.id, "NORTH").first())
        assertEquals(2, rows(link.screen, link.id, "Shelf").size)
        val key = groups.first().id
        val details = rows("locationPlants", key)
        assertEquals(listOf(plant.id, waiting.id), details.filter { it.screen == "plant" }.map { it.id })
        assertEquals(plant.id, details.single { it.warning }.id)
        assertEquals(1L, details.single { it.warning }.at)
        val due = details.single { it.screen == "locationDue" }
        assertEquals(plant.id, rows(due.screen, due.id).single().id)
        assertEquals(waiting.id, rows("locationPlants", key, "lily").single().id)
        assertEquals(plant.id, rows(due.screen, due.id, "#" + plant.id.take(8)).single().id)
        val csv = execute(ExportReport(due.screen, due.id)).csv()
        assertTrue("'=Inspect" in csv && waiting.id !in csv && "Next" !in csv)
        assertEquals(mature.id, rows("locationPlants", groups[1].id).single().id)
        assertEquals(other.id, rows("locationPlants", groups[2].id).single().id)
        assertEquals(archived.id, rows("locationPlants", groups.last().id).single().id)
        assertEquals(200, save("editZone", zone.id, "Bench").status)
        assertTrue("Bench" in execute(Workspace("locationPlants", key)).panel!!.subject)
        assertEquals(200, execute(BatchPlants(east.id, listOf(plant.id), "move", room = "South", zone = "Shelf")).status)
        assertTrue(rows(due.screen, due.id).isEmpty())
        assertEquals(plant.id, rows(due.screen, groups[2].id).single().id)
        for (group in groups.take(2)) {
            val foreign = group.id.replace(east.id, west.id)
            assertEquals(404, execute(Workspace("locationPlants", foreign)).status)
            assertEquals(404, execute(ExportReport("locationDue", foreign)).status)
        }
        assertEquals(422, execute(Workspace("locationPlants", east.id + ":site:extra")).status)
    }

    @Test fun filteredLocationExportsIncludeEveryPageButNeverEmptyOrUnmatchedLocations() {
        open().use { driver ->
            val database = ProfileDatabase(driver)
            val dashboard = database.dashboardQueries
            val newRoom = idForRecord()
            dashboard.insertRoom(newRoom, east.id, "Annex", "annex")
            repeat(22) { i ->
                val key = idForRecord()
                val name = "Shelf " + i.toString().padStart(2, '0')
                dashboard.insertZone(key, newRoom, name, name.lowercase())
                repeat(if (i == 0) 23 else 1) {
                    val id = idForRecord()
                    database.recordsQueries.insertPlant(id, east.id, plant.strainId, "A $it", 1)
                    database.recordsQueries.insertStage(idForRecord(), id, "planned", 1, 1)
                    dashboard.place(id, newRoom, key, 1)
                }
            }
        }
        val query = Workspace("locationReport", east.id, search = "annex")
        val page = execute(query)
        assertTrue(page.hasNext)
        val last = execute(query.copy(page = 2))
        assertEquals(2, last.panel!!.rows.size)
        assertFalse(last.hasNext)
        val key = page.panel!!.rows.first().id
        assertEquals(3, execute(Workspace("locationPlants", key, page = 2)).panel!!.rows.size)
        val csv = execute(ExportReport("locationReport", east.id, "annex")).csv().trimEnd().lines()
        assertEquals(23, csv.size)
        assertTrue("Shelf 21" in csv.last())
        assertEquals(24, execute(ExportReport("locationPlants", key, "Rose")).csv().trimEnd().lines().size)
        val empty = assertNotNull(execute(query.copy(search = "unknown")).panel)
        assertTrue(empty.rows.isEmpty())
        assertFalse(empty.canExport)
    }

    @Test fun renameUpdatesCurrentLabelsWithoutRewritingHistoryOrMovingPlants() {
        val history = placements()
        val editRoom = rows("room", room.id).single { it.screen == "editRoom" }
        val editZone = rows("zone", zone.id).single { it.screen == "editZone" }
        assertEquals("Shelf", execute(Workspace(editZone.screen, editZone.id)).panel?.fields?.single()?.value)
        assertEquals(200, save(editRoom.screen, editRoom.id, " West ").status)
        assertEquals(200, save(editZone.screen, editZone.id, "shelf").status)
        assertEquals(200, save(editZone.screen, editZone.id, "Tray").status)
        assertEquals(history, placements())
        val current = execute(GetPlant(plant.id)).data.single() as Plant
        assertEquals("West", current.room)
        assertEquals("Tray", current.zone)
        assertEquals(zone.id, rows("locations", east.id, "TRAY").single { it.screen == "zone" }.id)
        assertTrue(rows("locations", east.id, "Shelf").none { it.screen == "zone" })
        assertEquals(plant.id, rows("zone", zone.id, "rose").single { it.screen == "plant" }.id)
        assertEquals(plant.id, rows("zone", zone.id, "#" + plant.id.take(8)).single { it.screen == "plant" }.id)
    }

    @Test fun validationAndSearchRespectSiteRoomAndZoneBoundaries() {
        execute(CreatePlant(site("Other").id, "Rose", "B", "South", "Shelf"))
        assertEquals(200, save("editRoom", room.id, "South").status)
        assertEquals(200, save("newRoom", east.id, "West").status)
        assertEquals(200, save("newZone", room.id, "Bench").status)
        assertEquals("locationTaken", save("editRoom", room.id, "WEST").error)
        assertEquals("locationTaken", save("editZone", zone.id, " bench ").error)
        assertEquals(422, save("editZone", zone.id, " ").status)
        assertEquals(422, save("editRoom", room.id, "X".repeat(121)).status)
        assertEquals(404, save("editZone", room.id, "X").status)
        val noRoom = execute(CreatePlant(east.id, "Rose")).data.single()
        val noZone = execute(CreatePlant(east.id, "Rose", room = "South")).data.single()
        assertEquals(noRoom.id, rows("sitePlants", east.id).single { it.screen == "plant" }.id)
        assertEquals(noZone.id, rows("roomPlants", room.id).single { it.screen == "plant" }.id)
        assertEquals(plant.id, rows("zone", zone.id).single { it.screen == "plant" }.id)
        assertEquals(zone.id, rows("locations", east.id, "Shelf").single { it.screen == "zone" }.id)
    }
}

package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.io.files.Path

class WorkspaceLocationCoverTest {
    private val work = createTempDirectory()
    private val archive = Path(work.resolve("locations.cana").toString())
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    private val source = Profile("source")
    private val site = source.site("West")

    @AfterTest fun cleanup() { work.toFile().deleteRecursively() }

    private inner class Profile(name: String) {
        private val root = Path(Files.createDirectory(work.resolve(name)).toString())
        private fun open() = JdbcSqliteDriver("jdbc:sqlite:$root/profile.sqlite",
            Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)

        fun site(name: String) = localSites(SiteRequest.Create(name), { false }, { root }, ::open).data.single().id

        fun run(request: RecordRequest, attachment: ByteArray? = null) =
            localCall({ false }, ::open) { db, check -> RecordStore(db, root, check).execute(request, attachment) }

        fun add(kind: String, location: String, name: String) =
            run(AddPhoto(name, locationType = kind, locationId = location), png).data.single().id

        fun rows(screen: String, id: String, search: String = "") =
            assertNotNull(run(Workspace(screen, id, search = search)).panel).rows

        fun cover(screen: String, kind: String, location: String): String {
            val photo = rows(screen, location).single { it.label == "serverCurrentCover" }
            assertEquals("entryFile", photo.screen)
            assertEquals("image/png", photo.detail)
            assertNotNull((run(OpenDocument(photo.id)).data.single() as Document).path)
            val gallery = run(Documents(photosOnly = true, locationType = kind, locationId = location))
            assertEquals(photo.id, gallery.data.first().id)
            return photo.id
        }

        fun backup(restore: Boolean) = BackupRequest(if (restore) "restore" else "export", "")
            .execute(root, archive, ::open) { false }
    }

    private fun select(screen: String, location: String): Workspace {
        val picker = source.rows(screen, location).single { it.screen == "locationCovers" }
        assertTrue(source.rows(picker.screen, picker.id, "Missing photo").isEmpty())
        val choices = source.rows(picker.screen, picker.id, "Detail")
        val selected = choices.single { it.screen == "locationCover" }
        val preview = source.rows(selected.screen, selected.id)
        assertEquals(selected.name, preview.single { it.label == "photo" && it.screen == "entryFile" }.name)
        return Workspace(selected.screen, selected.id, save = true, values = mapOf("confirm" to "true"))
    }

    @Test fun siteRoomAndZoneKeepIndependentCoversAcrossNewAttachmentsAndBackup() {
        assertEquals(200, source.run(Workspace("newRoom", site, save = true, values = mapOf("name" to "Room"))).status)
        val room = source.rows("locations", site).single { it.screen == "room" }.id
        assertEquals(200, source.run(Workspace("newZone", room, save = true, values = mapOf("name" to "Zone"))).status)
        val zone = source.rows("room", room).single { it.screen == "zone" }.id
        val locations = listOf(Triple("locations", "site", site), Triple("room", "room", room), Triple("zone", "zone", zone))
        val expected = locations.map { (screen, kind, id) ->
            assertFalse(source.rows(screen, id).any { it.screen == "entryFile" })
            val first = source.add(kind, id, "Original.png")
            assertEquals(first, source.cover(screen, kind, id))
            assertFalse(source.rows(screen, id).any { it.screen == "locationCovers" })
            val selected = source.add(kind, id, "Detail.png")
            source.add(kind, id, "Another.png")
            assertEquals(200, source.run(select(screen, id)).status)
            source.add(kind, id, "Later.png")
            assertEquals(selected, source.cover(screen, kind, id))
            selected
        }
        val exported = source.backup(false)
        assertNull(exported.error)
        val restored = Profile("restored")
        assertEquals(exported, restored.backup(true))
        assertEquals(expected, locations.map { (screen, kind, id) -> restored.cover(screen, kind, id) })
    }

    @Test fun confirmationRejectsUnlinkedDocumentsAndAStaleChoice() {
        val original = source.add("site", site, "First.png")
        val next = source.add("site", site, "Detail.png")
        val other = source.add("site", source.site("East"), "Private.png")
        val pick = select("locations", site)
        assertEquals(422, source.run(pick.copy(values = mapOf("confirm" to "false"))).status)
        val forged = pick.copy(id = pick.id.replace(next, other))
        assertEquals(404, source.run(forged.copy(save = false, values = emptyMap())).status)
        assertEquals(404, source.run(forged).status)
        assertEquals(original, source.cover("locations", "site", site))
        assertEquals(200, source.run(pick).status)
        assertEquals("fileChanged", source.run(pick).error)
        assertEquals(next, source.cover("locations", "site", site))
    }
}

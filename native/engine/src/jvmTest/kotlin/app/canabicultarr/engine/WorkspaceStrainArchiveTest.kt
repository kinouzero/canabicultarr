package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Base64
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.io.files.Path

class WorkspaceStrainArchiveTest {
    private val work = createTempDirectory()
    private val source = Profile("source")
    private val site = localSites(SiteRequest.Create("East"), { false }, { source.root }, source::open).data.single()

    @AfterTest fun cleanUp() { work.toFile().deleteRecursively() }

    private inner class Profile(name: String) {
        val root = Path(java.nio.file.Files.createDirectory(work.resolve(name)).toString())
        fun open() = JdbcSqliteDriver("jdbc:sqlite:$root/profile.sqlite",
            Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)

        fun run(request: RecordRequest, bytes: ByteArray? = null) = localCall({ false }, ::open) { db, check ->
            RecordStore(db, root, check).execute(request, bytes)
        }

        fun confirm(row: Row, value: String = "true") =
            run(Workspace(row.screen, row.id, save = true, values = mapOf("confirm" to value)))

        fun backup(action: String, password: String) = BackupRequest(action, password)
            .execute(root, Path(work.resolve("backup").toString()), ::open, { false })
    }

    @Test fun archivedStrainsStayLinkedAcrossEncryptedBackupButCannotCreateNewPlantsUntilRestored() {
        val strain = source.run(SaveStrain("Rose", StrainTraits(aroma = "Sweet"))).data.single() as Strain
        val plant = source.run(CreatePlant(site.id, strain.name)).data.single() as Plant
        val note = source.run(AddEntry(plant.id, "Note")).data.single()
        val png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        val cover = source.run(AddPhoto("Cover.png", strainId = strain.id), png).data.single()
        val active = source.run(Workspace("strainArchive", search = "ROSE")).panel!!.rows
        val row = active.single { it.screen == "archiveStrain" }
        assertEquals("strainActive", row.badge)
        val form = source.run(Workspace(row.screen, row.id)).panel!!
        assertEquals(strain.name, form.subject)
        assertEquals("false", form.fields.single().value)
        assertEquals(422, source.confirm(row, "false").status)
        assertEquals(200, source.confirm(row).status)
        assertEquals(409, source.confirm(row).status)
        assertTrue(source.run(Strains(search = "rose")).data.isEmpty())
        val batch = CreatePlant(site.id, " ROSE ", quantity = 2)
        assertEquals("strainArchived", source.run(batch).error)
        assertEquals("duplicateStrain", source.run(SaveStrain("rose")).error)
        assertNull(source.run(RecordStage(plant.id, "growth")).error)
        val cutting = Workspace("cutting", plant.id, save = true,
            values = mapOf("name" to "New", "room" to "", "zone" to ""))
        assertEquals("strainArchived", source.run(cutting).error)

        val target = Profile("target")
        val password = idForRecord()
        val backup = source.backup("export", password)
        assertNull(backup.error)
        assertEquals(backup, target.backup("restore", password))
        assertEquals("strainArchived", target.run(batch).error)
        assertEquals(listOf(plant.id), target.run(Plants(site.id)).data.map { it.id })
        assertEquals(note, target.run(Entries(plant.id)).data.single())
        assertEquals(cover.id, target.run(Documents(plantId = plant.id, photosOnly = true)).data.single().id)
        assertEquals(strain.copy(version = strain.version + 1), target.run(GetStrain(strain.id)).data.single())

        val screen = active.single { it.screen == "archivedStrains" }.screen
        val restore = target.run(Workspace(screen, search = "#${strain.id.take(8)}")).panel!!.rows.single()
        assertEquals("archived", restore.badge)
        assertEquals(200, target.confirm(restore).status)
        assertEquals(409, target.confirm(row).status)
        assertEquals(strain.copy(version = strain.version + 2), target.run(Strains()).data.single())
        assertEquals(2, target.run(batch).data.size)
    }

    @Test fun filteringAndPagingUseOnlyEligibleRowsAndAnEditInvalidatesTheConfirmation() {
        val strains = List(22) { source.run(SaveStrain("Sample ${it + 10}")).data.single() as Strain }
        val page = Workspace("strainArchive", search = "Sample")
        val first = source.run(page)
        assertTrue(first.hasNext)
        val row = first.panel!!.rows.first { it.screen == "archiveStrain" }
        val edited = strains.first()
        assertEquals(200, source.run(SaveStrain("Other", id = edited.id, version = edited.version)).status)
        assertEquals("strainConflict", source.confirm(row).error)
        val last = source.run(page.copy(page = 2))
        assertFalse(last.hasNext)
        val finalRow = last.panel!!.rows.single()
        assertEquals(strains.last().name, finalRow.name)
        assertEquals(200, source.confirm(finalRow).status)
        assertFalse(source.run(page).hasNext)
        val catalog = source.run(Strains(search = "sample"))
        assertFalse(catalog.hasNext)
        assertEquals(20L, catalog.strainCount)
        assertTrue(source.run(Workspace("archivedStrains", search = "Other")).panel!!.rows.isEmpty())
    }
}

package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.Workspace
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class ConnectedReportTest {
    private val now = 1773337200000L

    private fun csv(result: RecordResult): String {
        val file = (result.data.single() as ExportedDocument).file
        assertTrue(file.name.endsWith(".csv"))
        return Base64.decode(file.content).decodeToString()
    }

    private fun export(screen: String) = Workspace(
        screen, exportFormat = "csv", reportAsOf = "refresh", reportLocale = "fr",
    )

    @Test fun siteExportsUseAllPagesAndDropTheEntireFileOnRevocation() = runBlocking {
        val query = export("serverOverviewWeek").copy(id = "site:example")
        val calls = mutableListOf<Int>()
        var allowed = true
        suspend fun read(page: Workspace): RecordResult {
            calls.add(page.page)
            assertEquals(Workspace(query.screen, query.id, page.page), page)
            if (!allowed && page.page == 2) throw SyncFailure(403)
            val row = if (page.page == 1) Row("serverPlantTotal", "5")
                else Row("strain", "=A1", "4", screen = "serverStrain", id = "private-id")
            return RecordResult(200, panel = Panel(query.screen, "A", listOf(row)), hasNext = page.page == 1)
        }
        val text = csv(connectedPanel(query, now, null, ::read))
        assertEquals(listOf(1, 2), calls)
        assertTrue(text.contains("serverPlantTotal") && text.contains("\"'=A1\""))
        assertFalse(text.contains("private-id"))
        allowed = false
        assertEquals(403, assertFailsWith<SyncFailure> { connectedPanel(query, now, null, ::read) }.status)
    }

    @Test fun guestOverviewProducesOnlyVisibleCountsAndLocalFileNames() = runBlocking {
        val query = export("guestOverview")
        val rows = listOf(
            Row(locationCounts = PlantCounts(2, 1, 0, 0, 1, 0)),
            Row(stageDistribution = listOf(StageSlice("custom", 1))),
            Row(name = "private", id = "private"),
        )
        val panel = Panel("siteOverview", "../../site", rows, stageNames = mapOf("custom" to "Example"))
        val page = RecordResult(200, panel = panel)
        val menu = connectedPanel(Workspace(query.screen), now, null) { page }.panel!!
        assertEquals(query.reportAsOf, menu.reportAsOf)
        assertTrue(menu.canExport)
        val report = connectedPanel(query.copy(exportFormat = "pdf"), now, null) { page }.overviewPdf!!
        assertTrue(report.filename.startsWith("Canabicultarr-overview-"))
        assertFalse(report.filename.contains('/'))
        val lines = report.pages.flatten()
        assertTrue(lines.any { it.name == "Example" && it.value == "1" })
        val text = csv(connectedPanel(query, now, null) { page })
        assertTrue(text.contains("activePlants"))
        assertFalse(text.contains("private") || text.contains("archived"))
    }

    @Test fun guestSamplesMustAgreeWithTheAuthorizedTotal() = runBlocking {
        val query = export("guestReadings").copy(id = "channel")
        val page = Panel("readingHistory", "A", listOf(Row("measurements", "2"), Row(name = "25 °C", at = now)))
        val incomplete = connectedPanel(query, now, null) { RecordResult(200, panel = page) }
        assertEquals("serverChanged", incomplete.error)
        assertTrue(incomplete.data.isEmpty())
        val result = connectedPanel(query, now, null) {
            RecordResult(200, panel = page.copy(rows = page.rows + Row(name = "17 °C", at = now - 60_000)))
        }
        assertTrue(csv(result).contains("17 °C"))
        val hidden = connectedPanel(Workspace(query.screen, query.id), now, null) {
            RecordResult(200, panel = Panel("readingHistory", rows = listOf(Row("serverNoSamples"))))
        }
        assertFalse(hidden.panel!!.canExport)
    }

    @Test fun exportCannotTurnIntoAWriteOrCreateAnUnboundedRequestLoop() = runBlocking {
        val query = export("serverOverviewMonth")
        for (invalid in listOf(query.copy(save = true), query.copy(exportFormat = "exe"), query.copy(page = 2),
            query.copy(values = mapOf("name" to "abc")), query.copy(reportAsOf = "outside"))) {
            assertEquals(422, connectedPanel(invalid, now, null) { fail("Unexpected network request") }.status)
        }
        var calls = 0
        val oversized = connectedPanel(query, now, null) {
            calls++
            RecordResult(200, panel = Panel(query.screen), hasNext = true)
        }
        assertEquals(20, calls)
        assertEquals(413, oversized.status)
        assertTrue(oversized.data.isEmpty())
    }
}

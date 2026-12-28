package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Instant

class WorkspaceStockReportTest {
    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val site = localSites(SiteRequest.Create("East"), { false }, { path }, ::open).data.single()
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, path, check).execute(request)
    }

    @AfterTest fun cleanUp() { root.toFile().deleteRecursively() }

    @Test fun rollingPeriodsUseTheSameInclusiveBoundariesForTotalsAndDetails() {
        val now = 1_800_000_000_000L
        val id = idForRecord()
        val oldest = now - 100 * STAGE_DAY_MS
        open().use { driver ->
            val queries = ProfileDatabase(driver).recordsQueries
            queries.insertItem(id, "Bottle", "ml", 2L, oldest)
            queries.insertMovement(idForRecord(), id, 1000L, oldest)
            for (days in listOf(90, 30, 7)) {
                val start = now - days * STAGE_DAY_MS
                queries.insertMovement(idForRecord(), id, -10L, start - 1)
                queries.insertMovement(idForRecord(), id, -1L, start)
            }
            queries.insertMovement(idForRecord(), id, -100L, now)
            queries.setBalance(867L, id)
        }
        fun panel(screen: String, key: String) = localCall({ false }, ::open) { db, check ->
            WorkspaceController(db, Workspace(screen, key), now, PlantBrowser(db, check), RecordStore(db, path, check), check).execute()
        }.panel!!
        val periods = execute(Workspace("stockPeriods")).panel!!.rows.filter { it.screen == "stockReport" }
        assertEquals(listOf("7", "30", "90", "all"), periods.map { it.id })
        val totals = listOf("1.01 ml", "1.12 ml", "1.23 ml", "1.33 ml")
        periods.forEachIndexed { index, period ->
            val report = panel(period.screen, period.id).rows.single()
            assertEquals(totals[index], report.detail)
            val rows = panel(report.screen, report.id).rows.filter { it.at != null }
            assertEquals(listOf(2, 4, 6, 7)[index], rows.size)
            assertEquals(now, rows.first().at)
            assertTrue(rows.all { it.label == "stockUnspecifiedReason" })
        }
        assertEquals(422, execute(Workspace("stockReport", "6")).status)
        assertEquals(422, execute(Workspace("stockWithdrawals", "7")).status)
    }

    @Test fun calendarDatesIncludeEachUtcBoundaryAndCarryThroughToTheSelectedItem() {
        val item = idForRecord()
        val start = Instant.parse("2024-02-29T00:00:00Z").toEpochMilliseconds()
        val end = Instant.parse("2024-03-01T23:59:59.999Z").toEpochMilliseconds()
        open().use { driver ->
            val queries = ProfileDatabase(driver).recordsQueries
            queries.insertItem(item, "Bottle", "ml", 2L, start - 2)
            queries.insertMovement(idForRecord(), item, 1000L, start - 2)
            queries.insertMovement(idForRecord(), item, -10L, start - 1)
            queries.insertMovement(idForRecord(), item, -100L, start)
            queries.insertMovement(idForRecord(), item, -200L, end)
            queries.insertMovement(idForRecord(), item, -20L, end + 1)
            queries.setBalance(670L, item)
        }
        execute(CreateItem("Other", "ml"))
        val picker = execute(Workspace("stockPeriods")).panel!!.rows.single { it.screen == "stockDates" }
        assertTrue(execute(Workspace(picker.screen)).panel!!.searchable)
        fun report(input: String): Panel {
            val selection = execute(Workspace(picker.screen, search = input)).panel!!.rows.single { it.screen.isNotEmpty() }
            return execute(Workspace(selection.screen, selection.id, search = "Bottle")).panel!!
        }
        val period = report("2024-02-29  2024-03-01")
        val itemRow = period.rows.single()
        assertEquals("3.00 ml", itemRow.detail)
        assertEquals(StockComparison("6.70 ml", 300.0 / 670, 1.0), itemRow.stockComparison)
        val details = execute(Workspace(itemRow.screen, itemRow.id)).panel!!
        assertTrue(period.subject.contains("UTC") && details.subject.contains(period.subject))
        assertEquals(listOf(end, start), details.rows.mapNotNull { it.at })
        assertEquals("1.00 ml", report("2024-02-29").rows.single().detail)
        assertEquals("0.00 ml", report("2024-03-04").rows.single().detail)
    }

    @Test fun stockBarsShareOnlyTheLargerOfThisItemsWithdrawalsAndCurrentBalance() {
        val bottle = execute(CreateItem("Bottle", "ml", 2)).data.single().id
        val rolls = execute(CreateItem("Rolls", "pcs")).data.single().id
        execute(CreateItem("Empty", "g"))
        for (change in listOf(100L, -100L, 400L)) execute(MoveStock(bottle, change))
        for (change in listOf(15L, -10L)) execute(MoveStock(rolls, change))
        val rows = execute(Workspace("stockReport", "all")).panel!!.rows.associateBy { it.name }
        assertEquals("1.00 ml", rows.getValue("Bottle").detail)
        assertEquals(StockComparison("4.00 ml", 0.25, 1.0), rows.getValue("Bottle").stockComparison)
        assertEquals(StockComparison("5 pcs", 1.0, 0.5), rows.getValue("Rolls").stockComparison)
        assertEquals(StockComparison("0 g", 0.0, 0.0), rows.getValue("Empty").stockComparison)
        assertTrue(execute(Workspace("stock")).panel!!.rows.all { it.stockComparison == null })
    }

    @Test fun invalidDatesDoNotOpenARangeOrBypassValidationInDetails() {
        for (invalid in listOf("2025-02-29", "2024-03-01 2024-02-29", "2024-12", "2024-01-01..")) {
            val panel = execute(Workspace("stockDates", search = invalid)).panel!!
            assertTrue(panel.rows.none { it.screen.isNotEmpty() })
            assertTrue(panel.rows.any { it.warning })
            assertEquals(422, execute(Workspace("stockReport", invalid)).status)
            assertEquals(422, execute(Workspace("stockWithdrawals", "$invalid:${idForRecord()}")).status)
        }
        assertEquals(422, execute(Workspace("stockDates", save = true)).status)
    }

    @Test fun reasonsMatchBothPrimaryAndSecondarySuppliesWithoutMislabelingOtherDebits() {
        val plant = execute(CreatePlant(site.id, "Rose", "A")).data.single() as Plant
        assertEquals(201, execute(RecordStage(plant.id, "growth")).status)
        val items = listOf("First", "Second").map { name ->
            execute(CreateItem(name, "ml", 2)).data.single().id.also { execute(MoveStock(it, 500L)) }
        }
        val care = LocalCare(idForRecord(), "wateringWithFertilizer", "Watering", "2",
            supplies = listOf(LocalSupply(items.first(), "1.15", true), LocalSupply(items.last(), "1.25")))
        assertEquals(201, execute(AddEntry(plant.id, "", care = care)).status)
        assertEquals(201, execute(MoveStock(items.last(), -2L)).status)
        fun debits(item: String) = execute(Workspace("stockWithdrawals", "all:$item")).panel!!.rows.filter { it.at != null }
        val first = debits(items.first()).single()
        assertEquals("2.30 ml", first.name)
        assertEquals(care.kind, first.label)
        val second = debits(items.last())
        val linked = second.single { it.label == care.kind }
        assertEquals("1.25 ml", linked.name)
        assertTrue(linked.detail.contains(plant.id.take(8)))
        assertEquals("0.02 ml", second.single { it.label == "stockUnspecifiedReason" }.name)
    }

    @Test fun unlinkingTheSeedStockDoesNotEraseTheOriginalWithdrawalReason() {
        val plant = execute(CreatePlant(site.id, "Rose", "June")).data.single() as Plant
        val stock = execute(CreateItem("Seeds", "pcs")).data.single().id
        execute(MoveStock(stock, 1))
        val fields = mapOf("kind" to "stockSeed", "minimum" to "0", "location" to "")
        assertEquals(200, execute(Workspace("item", stock, save = true, values = fields)).status)
        val link = Workspace("seedLink", plant.strainId, save = true, values = mapOf("item" to stock))
        assertEquals(200, execute(link).status)
        assertEquals(201, execute(RecordStage(plant.id, "sowing")).status)
        assertEquals(200, execute(link.copy(values = mapOf("item" to ""))).status)
        val debit = execute(Workspace("stockWithdrawals", "7:$stock")).panel!!.rows.single { it.at != null }
        assertEquals("sowing", debit.label)
        assertEquals("1 pcs", debit.name)
        assertTrue(debit.detail.contains(plant.id.take(8)))
    }

    @Test fun withdrawalsPageDeterministicallyAndPreserveQuantitiesAboveDoublePrecision() {
        val id = execute(CreateItem("Bulk", "g", 6)).data.single().id
        val units = 9_007_199_254_740_993L
        open().use { driver ->
            val queries = ProfileDatabase(driver).recordsQueries
            queries.insertMovement(idForRecord(), id, units, 100)
            queries.insertMovement(idForRecord(), id, -(units - RECORD_PAGE_SIZE), 101)
            repeat(RECORD_PAGE_SIZE.toInt()) { queries.insertMovement(idForRecord(), id, -1, 101) }
        }
        val report = execute(Workspace("stockReport")).panel!!.rows.single()
        assertEquals("9007199254.740993 g", report.detail)
        execute(CreateItem("Other", "g"))
        val totals = execute(ExportReport("stockReport", search = "bulk")).csv()
        assertTrue(totals.contains("\"9007199254.740993\""))
        assertFalse(totals.contains("Other"))
        val debitsCsv = execute(ExportReport(report.screen, report.id)).csv().trimEnd().split("\r\n")
        assertEquals(22, debitsCsv.size)
        assertEquals(20, debitsCsv.count { it.contains("\"0.000001\"") })
        assertEquals(1, debitsCsv.count { it.contains("\"9007199254.740973\"") })
        val query = Workspace(report.screen, report.id)
        val first = execute(query)
        val second = execute(query.copy(page = 2))
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        val debits = (first.panel!!.rows + second.panel!!.rows).filter { it.at != null }
        assertEquals(RECORD_PAGE_SIZE.toInt(), debits.count { it.name == "0.000001 g" })
        assertEquals(1, debits.count { it.name == "9007199254.740973 g" })
    }
}

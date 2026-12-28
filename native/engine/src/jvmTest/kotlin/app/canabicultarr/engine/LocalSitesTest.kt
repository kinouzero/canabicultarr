package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class LocalSitesTest {
    @Serializable private data class Example(val name: String, val status: Int, val normalized: String? = null)

    private fun withProfile(run: ((SiteRequest) -> SiteResult) -> Unit) {
        val directory = createTempDirectory()
        val path = directory.resolve("profile.sqlite")
        try {
            run { command ->
                localSites(command, { false }) {
                    JdbcSqliteDriver("jdbc:sqlite:$path", Properties(), ProfileDatabase.Schema)
                }
            }
        } finally {
            Files.deleteIfExists(path)
            Files.delete(directory)
        }
    }

    @Test
    fun siteNamesUseTheLaravelContract() = withProfile { execute ->
        val fixture = checkNotNull(javaClass.getResource("/site-names.json"))
        val cases = Json.decodeFromString<List<Example>>(fixture.readText())
        val created = mutableSetOf<Site>()
        for (case in cases) {
            val result = execute(SiteRequest.Create(case.name))
            assertEquals(case.status, result.status, case.name)
            when (case.status) {
                201 -> {
                    val site = result.data.single()
                    assertEquals(case.normalized, site.name)
                    assertEquals(site.id, Uuid.parse(site.id).toString())
                    created.add(site)
                }
                409 -> assertEquals("locations.errors.nameTaken", result.error)
                422 -> assertEquals("locations.validation.nameInvalid", result.error)
            }
        }
        assertEquals(created, execute(SiteRequest.ListPage()).data.toSet())
    }

    @Test
    fun reopenKeepsIdsAndPageBoundariesAndSeparatesProfiles() = withProfile { execute ->
        val b = execute(SiteRequest.Create("B")).data.single()
        val a = execute(SiteRequest.Create("a")).data.single()
        assertEquals(SiteResult(200, listOf(a), hasNext = true), execute(SiteRequest.ListPage(1, 1)))
        assertEquals(SiteResult(200, listOf(b)), execute(SiteRequest.ListPage(2, 1)))
        assertTrue(execute(SiteRequest.ListPage(Int.MAX_VALUE, 100)).data.isEmpty())
        withProfile { another -> assertEquals(SiteResult(200), another(SiteRequest.ListPage())) }
    }

    @Test
    fun rejectInvalidOrCancelledRequestsBeforeOpeningStorage() {
        var opens = 0
        fun execute(request: SiteRequest, cancel: Boolean = false) =
            localSites(request, { cancel }) {
                opens++
                error("private path")
            }
        assertEquals(499, execute(SiteRequest.ListPage(), true).status)
        assertEquals(422, execute(SiteRequest.ListPage(0, 1)).status)
        assertEquals(422, execute(SiteRequest.ListPage(1, 101)).status)
        assertEquals(422, execute(SiteRequest.Create(" ")).status)
        assertEquals(0, opens)
        assertEquals(SiteResult(500, error = "storageUnavailable"), execute(SiteRequest.ListPage()))
        assertFailsWith<IllegalArgumentException> {
            wire.decodeFromString<SiteRequest>("""{"operation":"createSite","name":"a","id":"forged"}""")
        }
    }
}

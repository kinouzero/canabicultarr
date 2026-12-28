package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.util.sha256
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private typealias Query = RecordRequest.Workspace

class ServerWorkspaceTest {
    private val session = NativeSession(
        "https://server.example.test", Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString(),
        "2099-01-01T00:00:00Z", "c".repeat(64), newCacheKey(),
    )
    private val submissions = mutableListOf<JsonObject>()
    private var response = """{"saved":true}"""

    private fun connected(check: suspend ServerSites.() -> Unit) = runBlocking {
        MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals(session.origin + "/api/v1/native/workspace", request.url.toString())
            assertEquals("Bearer " + session.token, request.headers[HttpHeaders.Authorization])
            val input = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("screen", "id", "page", "search", "save", "values"), input.keys)
            submissions += input
            respond("""{"data":$response}""")
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { it.check() }
        }
    }

    @Test fun connectedCardsKeepGrantedShortcutsAndRejectUnrelatedScreens() = connected {
        val id = Uuid.random()
        val request = Query("serverPlantList", "")
        response = """{"rows":[{"screen":"serverPlant","id":"$id","card":{
            "traits":["trait_f1","trait_indica"],"day":6,"wateringDue":true,
            "links":[{"screen":"serverEditPlant","id":"$id:2"}]}}]}"""
        val card = assertNotNull(workspace(request).panel?.rows?.single()?.card)
        assertEquals(6, card.day)
        assertEquals(true, card.wateringDue)
        assertEquals(CardLink("serverEditPlant", "$id:2"), card.links.single())
        response = response.replace("serverEditPlant", "serverSettings")
        assertFailsWith<SyncFailure> { workspace(request) }
        response = """{"rows":[{"screen":"serverPlant","id":"$id"}]}"""
        assertNull(workspace(request).panel?.rows?.single()?.card)

        val places = Query("serverLocations", "")
        response = """{"rows":[{"screen":"serverLocation","id":"site:$id","card":{
            "traits":[],"links":[],"roomCount":3,"zoneCount":5}}]}"""
        val counts = assertNotNull(workspace(places).panel?.rows?.single()?.card)
        assertEquals(3, counts.roomCount)
        assertNull(counts.plantCount)
        response = response.replace(":3,", ":-1,")
        assertFailsWith<SyncFailure> { workspace(places) }
    }

    @Test fun pairedPeriodNeedsValidTargetUnitsAndExplicitConfirmation() = connected {
        val product = Uuid.random()
        val open = Query("serverNewPeriod", "growth:1:-:$product")
        response = """{"values":{"name":"","unit":"days","start":"0","end":"","dose":"1.250","confirm":"false"}}"""
        val fields = workspace(open).panel!!.fields
        val values = fields.associate { it.key to it.value }
        assertEquals(422, workspace(open.copy(save = true, values = values)).status)
        val ready = values + ("confirm" to "true")
        assertEquals(422, workspace(open.copy(id = "growth:1:-:bad", save = true, values = ready)).status)
        assertEquals(422, workspace(open.copy(save = true, values = ready + ("unit" to "hours"))).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(open.copy(save = true, values = ready + ("unit" to "weeks"))).status)
        assertEquals(2, submissions.size)
    }

    @Test fun individualCareKeepsTemplateAndFileRevisionsSeparateFromStock() = connected {
        val plant = Uuid.random()
        val request = Query("serverFertilizePlant", "$plant:7:2:watered:" + Uuid.random())
        val template = "tpl:" + Uuid.random() + ":" + "f".repeat(64)
        val file = "file:" + Uuid.random() + ":" + "d".repeat(64)
        val choices = mapOf(template to "Daily", file to "Note.pdf") +
            List(25) { "tpl:${Uuid.random()}:${"f".repeat(64)}" to "Other" }
        val subjects = Json.encodeToString(choices)
        response = """{"values":{"water_liters":"2","template":"","attachment":"","comment":"","confirm":"false"},"subjects":$subjects}"""
        val fields = workspace(request).panel!!.fields
        assertEquals(27, fields.single { it.key == "template" }.options.size)
        assertEquals("Note.pdf", fields.single { it.key == "attachment" }.options.last().name)
        val values = fields.associate { it.key to it.value } + mapOf(
            "template" to template, "attachment" to file, "confirm" to "true",
        )
        response = """{"saved":true}"""
        for (invalid in listOf("template" to file, "attachment" to template, "attachment" to file.dropLast(1))) {
            assertEquals(422, workspace(request.copy(save = true, values = values + invalid)).status)
        }
        assertEquals(1, submissions.size)
        assertEquals(200, workspace(request.copy(save = true, values = values)).status)
        response = """{"values":{"careType":"","comment":"","template":"$template"},"subjects":{"$template":"Daily"}}"""
        val action = Query("serverMaintainPlant", "$plant:4:" + Uuid.random())
        assertFailsWith<SyncFailure> { workspace(action) }
        assertFailsWith<SyncFailure> { workspace(action.copy(id = action.id + ":" + Uuid.random())) }
        val selected = action.copy(id = action.id + ":" + template.split(':')[1])
        assertEquals(template, workspace(selected).panel!!.fields.single { it.key == "template" }.value)
    }

    @Test fun documentExportChecksTheDisplayedRevisionAndAuthorizationAfterReading() = runBlocking {
        val id = Uuid.random().toString()
        val contents = "private".encodeToByteArray()
        val file = RemoteFile(id, "../untrusted.exe", "Document", contents.size, 2, "text/plain", sha256(contents).toHexString())
        val revision = "2:" + file.sha256
        var valid = true
        var reads = 0
        MockEngine { request ->
            assertEquals("Bearer " + session.token, request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/v1/native/workspace" -> respond("""{"data":{"fileRevision":"$revision","rows":[{"label":"exportHint"}]}}""")
                "/api/v1/native/offline-files/selection" -> {
                    val body = request.body.toByteArray().decodeToString()
                    if ("ticket" in body) {
                        assertEquals("""{"ticket":"receipt"}""", body)
                        respond("""{"data":{"valid":$valid}}""")
                    } else {
                        assertEquals("""{"ids":["$id"]}""", body)
                        respond("""{"data":{"files":[${Json.encodeToString(file)}],"ticket":"receipt","expiresAt":"2099-01-01T00:00:00Z"}}""")
                    }
                }
                "/api/v1/native/offline-files/$id" -> {
                    reads++
                    respond(contents)
                }
                else -> fail(request.url.toString())
            }
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { server ->
                val request = Query("serverFile", id)
                val details = server.workspace(request).panel!!
                assertTrue(details.canExport)
                assertEquals(0, reads)
                val save = request.copy(exportFormat = "file", reportAsOf = details.reportAsOf, reportLocale = "fr")
                assertEquals(422, server.workspace(save.copy(search = "other")).status)
                assertEquals(409, server.workspace(save.copy(reportAsOf = "1:" + file.sha256)).status)
                assertEquals(0, reads)
                val copy = (server.workspace(save).data.single() as ExportedDocument).file
                assertEquals("Canabicultarr-$id.txt", copy.name)
                assertEquals(Base64.encode(contents), copy.content)
                valid = false
                assertEquals(409, assertFailsWith<SyncFailure> { server.workspace(save) }.status)
                assertEquals(2, reads)
            }
        }
    }

    @Test fun movingAFolderRequiresTwoRevisionsAndConfirmation() = connected {
        val id = Uuid.random().toString() + ":1"
        val move = Query("serverMoveFolder", id + ":" + Uuid.random() + ":2", save = true, values = mapOf("confirm" to "true"))
        assertEquals(422, workspace(move.copy(id = move.id.dropLast(2))).status)
        assertEquals(422, workspace(move.copy(values = mapOf("confirm" to "false"))).status)
        assertTrue(submissions.isEmpty())
        assertEquals(200, workspace(move).status)
        assertEquals(200, workspace(move.copy(id = "$id:root")).status)
        assertEquals(200, workspace(move.copy(id = id, screen = "serverRenameFolder", values = mapOf("name" to "Room"))).status)
        assertEquals(200, workspace(move.copy(id = id, screen = "serverDeleteFolder")).status)
    }

    @Test fun customStageSplitRequiresAnActionAndAcceptsAnIndefiniteStage() = connected {
        val form = Query("serverInsertStage", "growth:3:repot_flowering")
        response = """{"values":{"name":"","icon":"leaf","days":"","action":"","confirm":"false"}}"""
        val fields = workspace(form).panel!!.fields
        val values = fields.associate { it.key to it.value } + mapOf("name" to "Testing", "confirm" to "true")
        assertEquals(422, workspace(form.copy(save = true, values = values)).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(form.copy(save = true, values = values + ("action" to "Finish"))).status)
        assertEquals(2, submissions.size)
    }

    @Test fun connectedStageChangesRequireAnExplicitDestinationRevisionAndConfirmation() = connected {
        val place = "zone:" + Uuid.random()
        val request = Query("serverStageDestination", "growth:3:$place")
        response = """{"values":{"confirm":"false"}}"""
        assertEquals("/settings/lifecycle", workspace(request).panel!!.webPath)
        assertEquals(422, workspace(request.copy(save = true, values = mapOf("confirm" to "false"))).status)
        assertEquals(422, workspace(request.copy(id = "growth:$place")).status)
        val action = Query("serverEditTransition", "growth:3:-:archived")
        response = """{"values":{"name":"","icon":"archive","requires_harvest_weight":"false","confirm":"false"}}"""
        val fields = workspace(action).panel!!.fields
        assertEquals(stageSymbols.keys, fields.single { it.key == "icon" }.options.map { it.value }.toSet())
        val values = fields.associate { it.key to it.value } + mapOf("name" to "Finish", "confirm" to "true")
        assertEquals(422, workspace(action.copy(save = true, values = values + ("icon" to "bad"))).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(action.copy(save = true, values = values)).status)
        assertEquals(3, submissions.size)
    }

    @Test fun connectionEditsOnlyOfferUnlockedFieldsAndCheckResultsStayDistinct() = connected {
        val edit = Query("serverCollectionSettings", "homebridge:4")
        response = """{"values":{"intervalSeconds":"120"}}"""
        assertEquals("intervalSeconds", workspace(edit).panel!!.fields.single().key)
        for (bad in listOf("1", "61", "-60", "86460", "none")) {
            assertEquals(422, workspace(edit.copy(save = true, values = mapOf("intervalSeconds" to bad))).status)
        }
        val check = Query("serverCheckConnection", "homebridge:4", save = true, values = mapOf("confirm" to "true"))
        assertEquals(422, workspace(check.copy(id = "mail:4")).status)
        assertEquals(422, workspace(check.copy(values = mapOf("confirm" to "false"))).status)
        assertEquals(1, submissions.size)
        MockEngine { respond("{}", status = io.ktor.http.HttpStatusCode.ServiceUnavailable) }.use { client ->
            val paired = this@ServerWorkspaceTest.session
            ServerSites(instanceOrigin(paired.origin), client, paired).use { sites ->
                assertEquals("serverCheckFailed", sites.workspace(check).error)
                assertEquals(503, assertFailsWith<SyncFailure> { sites.workspace(edit) }.status)
            }
        }
    }

    @Test fun connectedTrendsPreserveEmptyIntervalsAndRejectInvalidCoordinates() = connected {
        val request = Query("serverTrendWeek", id = Uuid.random().toString())
        fun trend(samples: String) = """{"reportAsOf":"2026-10-25T02:30:15.123456Z","rows":[{"readingTrend":[$samples]}]}"""
        response = trend("0,null,0.5,1")
        val panel = workspace(request).panel!!
        assertEquals(listOf(0.0, null, 0.5, 1.0), panel.rows.single().readingTrend)
        assertTrue(panel.canExport)
        assertEquals("2026-10-25T02:30:15.123456Z", panel.reportAsOf)
        for (invalid in listOf("", "null", "-0.1", "1.1", List(33) { "0.5" }.joinToString())) {
            response = trend(invalid)
            assertFailsWith<SyncFailure> { workspace(request) }
        }
        response = trend("1")
        assertFailsWith<SyncFailure> { workspace(Query("serverHome")) }
        response = """{"rows":[{"label":"serverNoSamples"}]}"""
        assertFalse(workspace(request).panel!!.canExport)
    }

    @Test fun comparisonPanelsKeepAlignedSeriesSeparateFromExportableReports() = connected {
        val ids = List(3) { Uuid.random().toString() }
        val selection = ids.joinToString(":")
        val request = Query("serverCompareDay", selection)
        val time = "2026-10-25T02:30:15.123456Z"
        val previous = Query("serverPreviousDay", "${ids.first()}:$time")
        for (invalid in listOf(
            request.copy(id = ids.first()), request.copy(id = "$selection:${ids.first()}"),
            request.copy(id = "${ids.first()}:${ids.first()}"), previous.copy(id = ids.first()),
            previous.copy(search = "test"), request.copy(page = 2),
            request.copy(reportAsOf = time, exportFormat = "csv", reportLocale = "en")
        )) assertEquals(422, workspace(invalid).status)
        assertTrue(submissions.isEmpty())
        response = """{"rows":[{"readingTrend":[0,null]},{"readingTrend":[0.25,1]}]}"""
        assertEquals(2, workspace(previous).panel!!.rows.size)
        val panel = workspace(request).panel!!
        assertFalse(panel.canExport)
        assertEquals(listOf(0.25, 1.0), panel.rows.last().readingTrend)
        response = """{"rows":[{"readingTrend":[0,null]},{"readingTrend":[1]}]}"""
        assertFailsWith<SyncFailure> { workspace(request) }
        response = """{"reportAsOf":"$time","rows":[{"readingTrend":[1]}]}"""
        assertFailsWith<SyncFailure> { workspace(previous) }
    }

    @Test fun assignmentChangesUseTheSelectedRecordAndRequireAnExplicitChoice() = connected {
        val plant = Uuid.random().toString()
        val device = Uuid.random().toString()
        val location = device + ":zone:" + Uuid.random() + ":" + "f".repeat(64)
        val edit = "$plant:7:$device"
        for ((target, screens) in listOf(
            location to listOf("serverAttachLocation", "serverDetachLocation"),
            "room:$device:0123456789abcdef" to listOf("serverHideLocationChannels", "serverResetLocationChannels"),
            edit to listOf("serverAttachPlantDevice", "serverDetachPlantDevice"),
            "$plant:7" to listOf("serverHidePlantChannels", "serverResetPlantChannels"),
        )) for (screen in screens) {
            val request = Query(screen, target)
            response = """{"subject":"Linked equipment","values":{"confirm":"false"}}"""
            assertEquals(screen, workspace(request).panel!!.action)
            response = """{"saved":true}"""
            val submit = request.copy(save = true, values = mapOf("confirm" to "true"))
            val count = submissions.size
            assertEquals(422, workspace(submit.copy(id = plant)).status)
            assertEquals(422, workspace(submit.copy(values = mapOf("confirm" to "false"))).status)
            assertEquals(count, submissions.size)
            assertEquals(200, workspace(submit).status)
            assertEquals(target, submissions.last()["id"]!!.jsonPrimitive.content)
        }
    }

    @Test fun channelOrderStaysWithinTheCardAndDashboardLimit() = connected {
        val id = Uuid.random().toString()
        val channel = Uuid.random()
        for (request in listOf(
            Query("serverEditPlantChannel", "$id:1:$channel"),
            Query("serverEditLocationChannel", "zone:$id:0123456789abcdef:$channel"),
        )) {
            val count = submissions.size
            response = """{"values":{"visible":"true","position":"3"}}"""
            val fields = workspace(request).panel!!.fields
            assertEquals(listOf("true", "3"), fields.map { it.value })
            response = """{"saved":true}"""
            fun submit(rank: String) = request.copy(save = true, values = mapOf("visible" to "true", "position" to rank))
            for (invalid in listOf("0", "101", "-1", "x", "1.5")) assertEquals(422, workspace(submit(invalid)).status)
            assertEquals(count + 1, submissions.size)
            assertEquals(200, workspace(submit("1")).status)
            assertEquals(200, workspace(submit("100")).status)
        }
    }

    @Test fun favoritesRequireAnExplicitChoiceOnTheSelectedChannel() = connected {
        for (screen in listOf("serverPinChannel", "serverUnpinChannel")) {
            val request = Query(screen, Uuid.random().toString())
            response = """{"subject":"Room 2","values":{"confirm":"false"}}"""
            assertEquals(screen, workspace(request).panel!!.action)
            response = """{"saved":true}"""
            val submit = request.copy(save = true)
            assertEquals(422, workspace(submit.copy(values = mapOf("confirm" to "false"))).status)
            assertEquals(200, workspace(submit.copy(values = mapOf("confirm" to "true"))).status)
            assertEquals(request.id, submissions.last()["id"]!!.jsonPrimitive.content)
        }
    }

    @Test fun alertCreationKeepsTheChannelAndUsesTheCorrectRuleFields() = connected {
        val sensor = Uuid.random().toString()
        val threshold = Query("serverAddThreshold", id = sensor)
        val missing = Query("serverAddMissing", id = sensor)
        val shared = mapOf("name" to "Temperature", "severity" to "warning", "is_enabled" to "true")
        val limits = shared + mapOf("minimum" to "-1.2", "maximum" to "", "max_age_seconds" to "600")
        val delay = shared + ("delay_seconds" to "300")
        assertEquals(422, workspace(threshold.copy(save = true, values = delay)).status)
        assertEquals(422, workspace(missing.copy(save = true, values = limits)).status)
        assertTrue(submissions.isEmpty())
        assertEquals(200, workspace(threshold.copy(save = true, values = limits)).status)
        assertEquals(200, workspace(missing.copy(save = true, values = delay)).status)
        assertTrue(submissions.all { it.getValue("id").jsonPrimitive.content == sensor })
    }

    @Test fun reportExportUsesOnlyTheBoundedFileEndpointForTheRequestedPeriod() = runBlocking<Unit> {
        var requests = 0
        val report = Query("serverTrendDay", id = Uuid.random().toString(), reportAsOf = "2026-12-01T04:30:12.123456Z",
            exportFormat = "csv", reportLocale = "fr")
        var data = Base64.encode("\uFEFFmeasurement_id,sensor_id,example".encodeToByteArray())
        MockEngine { outgoing ->
            requests++
            assertEquals(session.origin + "/api/v1/native/reading-exports", outgoing.url.toString())
            assertEquals("Bearer " + session.token, outgoing.headers[HttpHeaders.Authorization])
            val input = Json.parseToJsonElement(outgoing.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("screen", "id", "reportAsOf", "exportFormat", "locale"), input.keys)
            assertEquals(report.reportAsOf, input.getValue("reportAsOf").jsonPrimitive.content)
            assertEquals("fr", input.getValue("locale").jsonPrimitive.content)
            respond("""{"data":{"content":"$data","name":"../wrong.exe"}}""")
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { server ->
                for (bad in listOf(report.copy(reportAsOf = ""), report.copy(screen = "serverHome"),
                    report.copy(exportFormat = "exe"), report.copy(save = true), report.copy(id = "wrong"),
                    report.copy(page = 2), report.copy(reportLocale = "unknown"))) {
                    assertEquals(422, server.workspace(bad).status)
                }
                assertEquals(0, requests)
                val file = (server.workspace(report).data.single() as ExportedDocument).file
                assertEquals("Canabicultarr-serverTrendDay-2026-12-01.csv", file.name)
                assertEquals(data, file.content)
                val pdf = report.copy(exportFormat = "pdf")
                assertFailsWith<SyncFailure> { server.workspace(pdf) }
                data = Base64.encode("%PDF-1.6".encodeToByteArray())
                assertEquals(data, (server.workspace(pdf).data.single() as ExportedDocument).file.content)
                data = "invalid!"
                assertFailsWith<SyncFailure> { server.workspace(pdf) }
                data = Base64.encode(ByteArray(2 * 1024 * 1024 + 1).also { "%PDF-".encodeToByteArray().copyInto(it) })
                assertFailsWith<SyncFailure> { server.workspace(pdf) }
            }
        }
    }

    @Test fun thumbnailsAreBoundedAndOptional() = connected {
        fun jpeg(width: Int): String = Base64.encode(byteArrayOf(
            -1, -40, -1, -32, 0, 2, -1, -64, 0, 8, 8, 0, 1, 0, width.toByte(), 0, -1, -39,
        ))
        val thumbnails = listOf(jpeg(160), jpeg(161), "!invalid", "A".repeat(32772), "/9j/2Q==")
        response = thumbnails.joinToString(prefix = """{"rows":[""", postfix = "]}") {
            """{"screen":"serverLinkStrainImage","name":"Photo","thumbnail":"$it"}"""
        }
        val rows = workspace(Query("serverStrainImages")).panel!!.rows
        assertEquals(thumbnails.first(), rows.first().thumbnail)
        assertTrue(rows.drop(1).all { it.thumbnail == null && it.name == "Photo" })
    }

    @Test fun onlyAnExplicitPhotoSaveMaySendBytes() = connected {
        val request = Query("serverUploadImage", id = "strain:" + Uuid.random() + ":7")
        response = """{"subject":"Example","values":{"photo":""}}"""
        val form = workspace(request).panel!!
        assertEquals("photo", form.fields.single().kind)
        assertEquals("serverUploadPhoto", form.action)
        val save = request.copy(save = true, values = mapOf("photo" to ""))
        val photo = byteArrayOf(-1, -40, -1, -1, -39)
        for (invalid in listOf(
            request, save.copy(screen = "serverHome"), save.copy(id = "bad-id"), save.copy(search = "test"),
            save.copy(values = mapOf("photo" to "untrusted")), save.copy(id = request.id.dropLast(1) + "0"),
        )) assertEquals(422, workspace(invalid, photo).status)
        for (bytes in listOf(null, "bad file".encodeToByteArray(), "%PDF-".encodeToByteArray(), ByteArray(TRANSFER_LIMIT + 1))) {
            assertEquals(422, workspace(save, bytes).status)
        }
        assertEquals(1, submissions.size)
        for (kind in listOf("plant", "site", "room", "zone")) {
            val revision = if (kind == "plant") "1" else "a".repeat(64)
            val target = kind + ":" + Uuid.random() + ":" + revision
            assertEquals(200, workspace(request.copy(id = target)).status)
        }
        response = """{"values":{"photo":"https://external.example.com/image"}}"""
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(request) }.status)
    }

    @Test fun navigationAndFormsUseOnlyThePairedOrigin() = connected {
        val command = wire.decodeFromString<ConnectionCommand>(
            """{"operation":"workspace","workspace":{"screen":"serverUsers","page":2,"search":"Ann"}}"""
        )
        response = """{"rows":[{"screen":"serverUser","name":"Ann","id":"abc","badge":"serverActive"}],"hasNext":true,"searchable":true}"""
        val result = workspace(command.workspace!!)
        assertTrue(result.hasNext)
        val page = assertNotNull(result.panel)
        assertEquals("serverUser", page.rows.single().label)
        assertTrue(page.searchable)
        assertFalse(page.canExport)
        assertEquals("2", submissions.single()["page"].toString())
        assertEquals("Ann", submissions.single()["search"]!!.jsonPrimitive.content)

        val request = Query("serverPreferences", id = "27")
        response = """{"values":{"locale":"fr","push_enabled":"false","email_enabled":"true"}}"""
        val form = workspace(request).panel!!
        assertEquals("fr", form.fields.single { it.kind == "choice" }.value)
        val values = form.fields.associate { it.key to it.value } + ("locale" to "en")
        assertEquals(422, workspace(request.copy(save = true, values = values + ("role" to "admin"))).status)
        response = """{"saved":true}"""
        val saved = workspace(request.copy(save = true, values = values))
        assertEquals(200, saved.status)
        assertNull(saved.panel)
        assertEquals(3, submissions.size)
        assertEquals("27", submissions.last()["id"]!!.jsonPrimitive.content)
        assertEquals("en", submissions.last()["values"]!!.jsonObject["locale"]!!.jsonPrimitive.content)
    }

    @Test fun connectedFormsPreserveUnsetTraitsAndRequireExplicitConfirmation() = connected {
        response = """{"values":{"name":"Luna","classification":"","seed_type":"","is_triploid":"false","is_f1":"true",
            "source_url":"","thc":"","cbd":"","theoretical_yield":"","lineage":"","aroma":"","reported_effects":"","notes":""}}"""
        val request = Query("serverEditStrain", "id:revision")
        val fields = workspace(request).panel!!.fields
        assertTrue(fields.single { it.key == "seed_type" }.options.any { it.value.isEmpty() })
        val values = fields.associate { it.key to it.value }
        response = """{"saved":true}"""
        assertEquals(422, workspace(request.copy(save = true, values = values + ("classification" to "unknown"))).status)
        assertEquals(200, workspace(request.copy(save = true, values = values)).status)
        val confirm = Query("serverMoveFile", "file:revision:root", save = true, values = mapOf("confirm" to "false"))
        assertEquals(422, workspace(confirm).status)
        assertEquals(200, workspace(confirm.copy(values = mapOf("confirm" to "true"))).status)
        assertEquals(3, submissions.size)
    }

    @Test fun singlePlantAndLocationEditsDoNotAcceptBatchOrParentFields() = connected {
        val care = Query("serverMaintainPlant", "${Uuid.random()}:1:${Uuid.random()}", save = true, values = mapOf("careType" to "Check", "comment" to ""))
        assertEquals(200, workspace(care).status)
        assertEquals(422, workspace(care.copy(values = care.values + ("plant_" + Uuid.random() + "_1" to "true"))).status)
        val room = Query("serverAddRoom", "site:id", save = true, values = mapOf(
            "name" to "North", "code" to "", "description" to "", "watering_alert_days" to "",
        ))
        assertEquals(422, workspace(room.copy(values = room.values + ("site_id" to "other"))).status)
        assertEquals(200, workspace(room).status)
        assertEquals(2, submissions.size)
    }

    @Test fun plantSelectionIsExplicitVersionedAndLimitedToTheCurrentPage() = connected {
        val key = "plant_" + Uuid.random() + "_13"
        val query = Query("serverCareBatch", id = Uuid.random().toString(), page = 2, search = "Ann")
        response = """{"subjects":{"$key":"Anna"},"values":{"$key":"false","careType":"","comment":""},"searchable":true}"""
        val panel = workspace(query).panel!!
        assertEquals("Anna", panel.fields.single { it.kind == "toggle" }.subject)
        val care = query.copy(save = true, values = mapOf("careType" to "Check", "comment" to "", key to "false"))
        assertEquals(422, workspace(care).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(care.copy(values = care.values + (key to "true"))).status)
        assertEquals("1", submissions.last()["page"].toString())
        assertEquals("true", submissions.last()["values"]!!.jsonObject[key]!!.jsonPrimitive.content)
        assertEquals(2, submissions.size)
    }

    @Test fun strainBatchKeepsUnchangedValuesAndRequiresAnExplicitSelectionAndPatch() = connected {
        val fields = listOf("classification", "is_triploid", "is_f1", "seed_type", "thc", "cbd", "theoretical_yield",
            "lineage", "aroma", "reported_effects", "source_url").associateWith { "" }
        val subjects = (1..100).associate { "strain_" + Uuid.random() + "_13" to "Record $it" }
        val key = subjects.keys.first()
        val initial = fields + subjects.mapValues { "false" }
        val query = Query("serverStrainBatch", page = 2, search = "Record")
        fun page(values: Map<String, String>) =
            """{"subjects":${Json.encodeToString(subjects)},"values":${Json.encodeToString(values)},"searchable":true}"""
        response = page(initial)
        val panel = workspace(query).panel!!
        assertEquals(100, panel.fields.count { it.kind == "toggle" && it.subject.isNotBlank() })
        assertEquals(initial, panel.fields.associate { it.key to it.value })
        val selected = initial + (key to "true")
        val save = query.copy(save = true)
        val valid = selected + mapOf("is_f1" to "false", "seed_type" to "clear")
        for (invalid in listOf(
            initial + ("is_f1" to "false"), selected, selected + ("aroma" to "  "),
            selected + ("is_f1" to "clear"), valid - "source_url",
            valid - key + (key.replace("strain_", "plant_") to "true"),
            valid + ("strain_" + Uuid.random() + "_1" to "true"),
        )) assertEquals(422, workspace(save.copy(values = invalid)).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(save.copy(values = valid)).status)
        assertEquals(2, submissions.size)
        val sent = submissions.last()
        assertEquals("1", sent["page"].toString())
        assertEquals("", sent["search"]!!.jsonPrimitive.content)
        assertEquals(valid, sent["values"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        for (unsafe in listOf(selected, initial + ("is_triploid" to "true"), initial - key)) {
            response = page(unsafe)
            assertEquals(502, assertFailsWith<SyncFailure> { workspace(query) }.status)
        }
        response = """{"searchable":true}"""
        assertTrue(workspace(query).panel!!.fields.isEmpty())
    }

    @Test fun recordLinksUseTheServerVersionAndExplicitConsent() = connected {
        val id = "${Uuid.random()}:4:${Uuid.random()}:8"
        val screens = listOf("serverLinkSeedStock", "serverUnlinkSeedStock", "serverLinkStrainImage", "serverLinkRecordImage")
        for (screen in screens) {
            val request = Query(screen, id)
            response = """{"subject":"Autumn","values":{"confirm":"false"}}"""
            val form = workspace(request).panel!!
            assertEquals("false", form.fields.single().value)
            val submit = request.copy(save = true)
            assertEquals(422, workspace(submit.copy(values = mapOf("confirm" to "false"))).status)
            response = """{"saved":true}"""
            assertEquals(200, workspace(submit.copy(values = mapOf("confirm" to "true"))).status)
            assertEquals(id, submissions.last()["id"]!!.jsonPrimitive.content)
        }
        assertEquals(screens.size * 2, submissions.size)
    }

    @Test fun locationScopesAndHistoryStayBoundToTheirRecord() = connected {
        val place = "room:" + Uuid.random()
        val plant = Uuid.random().toString()
        response = """{"rows":[{"screen":"serverPlantHistory","id":"$plant","label":"plantEvent_updated"}]}"""
        assertEquals(200, workspace(Query("serverPlants", place)).status)
        assertEquals(200, workspace(Query("serverPlantHistory", plant, page = 2)).status)
        assertEquals(200, workspace(Query("serverPlantHistory", plant + ":" + Uuid.random())).status)
        assertEquals(422, workspace(Query("serverPlantHistory", "$plant:all")).status)
        assertEquals(422, workspace(Query("serverMoveBatch", "zone:all:$place")).status)
        assertEquals(200, workspace(Query("serverMoveBatch", "$place:zone:" + Uuid.random())).status)
        assertEquals(4, submissions.size)
    }

    @Test fun dashboardPreferencesAndSelfEditsRequireAnAccountRevision() = connected {
        val revision = "f0123456789abcde"
        val query = Query("serverDisplayPreferences", revision)
        response = """{"values":{"status":"due","channels":"false"}}"""
        assertEquals(listOf("due", "false"), workspace(query).panel!!.fields.map { it.value })
        val save = query.copy(save = true, values = mapOf("status" to "all", "channels" to "true"))
        assertEquals(422, workspace(save).status)
        assertEquals(422, workspace(Query("serverEditAccount", "")).status)
        val edit = Query("serverEditAccount", revision, save = true, values = mapOf("name" to "Jane"))
        assertEquals(422, workspace(edit.copy(values = edit.values + ("email" to "test@example.com"))).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(edit).status)
        assertEquals(200, workspace(save.copy(values = save.values + ("status" to "planned"))).status)
    }

    @Test fun themeMenuOpensVersionedEditorsAndRestrictsPresetChoices() = connected {
        val root = Query("serverThemes")
        val links = listOf("serverThemePreset", "serverThemeLight", "serverThemeLightActions", "serverThemeDark", "serverThemeDarkActions")
        val rows = links.map { mapOf("screen" to it, "id" to "27") }
        response = """{"rows":${Json.encodeToString(rows)},"webPath":"//other.example/path"}"""
        val menu = workspace(root).panel!!
        assertEquals("/settings/themes", menu.webPath)
        assertTrue(menu.fields.isEmpty())
        assertEquals(links, menu.rows.map { it.screen })
        val preset = Query(menu.rows.first().screen, menu.rows.first().id)
        response = """{"values":{"preset":"custom"}}"""
        val field = workspace(preset).panel!!.fields.single()
        assertEquals("choice", field.kind)
        assertEquals("custom", field.value)
        assertEquals(setOf("botanical", "ocean", "terracotta", "slate", "custom"), field.options.map { it.value }.toSet())
        val save = preset.copy(save = true, values = mapOf("preset" to "slate"))
        response = """{"saved":true}"""
        for (invalid in listOf(
            root.copy(id = "27"), root.copy(save = true, values = save.values), Query("serverThemeOther", "27"),
            preset.copy(id = ""), save.copy(id = "0"), save.copy(values = mapOf("preset" to "other")),
        )) assertEquals(422, workspace(invalid).status)
        assertEquals(2, submissions.size)
        assertEquals(200, workspace(save).status)
        assertEquals("27", submissions.last()["id"]!!.jsonPrimitive.content)
    }

    @Test fun themeColorFormsPreservePaletteOrderAndRejectInvalidInputBeforeSending() = connected {
        val base = listOf("canvas", "surface", "subtle", "border", "text", "muted", "accent", "accentText",
            "focus", "success", "warning", "danger", "info")
        val actions = listOf("overlay", "actionWater", "actionPlant", "actionHarvest", "actionMaintenance",
            "actionEdit", "actionMedia", "actionLink", "shadow", "photoOverlay", "photoText")
        fun page(colors: Map<String, String>) = """{"values":${Json.encodeToString(colors)}}"""
        for (mode in listOf("Light", "Dark")) for ((suffix, keys) in listOf("" to base, "Actions" to actions)) {
            val query = Query("serverTheme$mode$suffix", "9")
            val colors = keys.reversed().associateWith { "#a1B2c3" }
            response = page(colors)
            val fields = workspace(query).panel!!.fields
            assertEquals(keys, fields.map { it.key })
            assertTrue(fields.all { it.kind == "text" && it.required && it.value == colors[it.key] })
            val save = query.copy(save = true, values = colors + (keys.last() to "#FF0000"))
            val count = submissions.size
            for (bad in listOf("", "123456", "#123", "#GG0000", "#12345678")) {
                assertEquals(422, workspace(save.copy(values = colors + (keys.last() to bad))).status)
            }
            assertEquals(422, workspace(save.copy(values = colors - keys.first())).status)
            assertEquals(422, workspace(save.copy(values = colors + ("preset" to "custom"))).status)
            assertEquals(422, workspace(save.copy(id = "9x")).status)
            assertEquals(count, submissions.size)
            response = """{"saved":true}"""
            assertEquals(200, workspace(save).status)
            assertEquals(save.values, submissions.last()["values"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
            response = page(colors + (keys.first() to "invalid"))
            assertEquals(502, assertFailsWith<SyncFailure> { workspace(query) }.status)
        }
    }

    @Test fun correctionsAndLibraryChoicesRequireConfirmationAndBothRevisions() = connected {
        val plant = Uuid.random().toString()
        val event = "$plant:" + Uuid.random() + ":7"
        val file = Uuid.random().toString()
        val correct = Query("serverCorrectEvent", event)
        response = """{"values":{"comment":"","reason":"","confirm":"false","water_liters":"0.5","with_products":"false"}}"""
        val fields = workspace(correct).panel!!.fields.associate { it.key to it.value }
        assertEquals("0.5", fields["water_liters"])
        val save = correct.copy(save = true, values = fields + ("confirm" to "true"))
        assertEquals(422, workspace(save).status)
        val fixed = save.values + ("reason" to "Correct amount")
        assertEquals(422, workspace(save.copy(values = fixed + ("type" to "other"))).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(save.copy(values = fixed)).status)
        for ((screen, target) in listOf(
            "serverSetCover" to "zone:$plant:" + "a".repeat(64),
            "serverSetCover" to "plant:$plant:9",
            "serverAttachEventFile" to event,
        )) {
            val choice = Query(screen, "$target:$file:3", save = true, values = mapOf("confirm" to "true"))
            assertEquals(422, workspace(choice.copy(id = "$target:$file")).status)
            assertEquals(422, workspace(choice.copy(values = mapOf("confirm" to "false"))).status)
            assertEquals(200, workspace(choice).status)
        }
    }

    @Test fun changingThePlantPotRequiresTheRightPlantAndAnExplicitDisposition() = connected {
        val plant = Uuid.random().toString()
        val key = "$plant:12"
        response = """{"potPicker":"$key"}"""
        val route = workspace(Query("serverPlant", plant)).panel!!.rows.single()
        assertEquals("serverPlantPots", route.screen)
        assertEquals(key, route.id)
        response = """{"potPicker":"$key","rows":[{"label":"serverTypeContainer","name":"Clay","detail":"3 L"}]}"""
        val assigned = workspace(Query("serverPlant", plant)).panel!!.rows.single()
        assertEquals("Clay", assigned.name)
        assertEquals("serverPlantPots", assigned.screen)
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(Query("serverPlant", Uuid.random().toString())) }.status)
        val change = Query("serverChangePot", "$key:${Uuid.random()}:${Uuid.random()}:${Uuid.random()}")
        response = """{"values":{"previous":"","confirm":"false"}}"""
        val fields = workspace(change).panel!!.fields
        assertEquals(listOf("", "recover", "discard"), fields.first().options.map { it.value })
        val save = change.copy(save = true, values = mapOf("previous" to "", "confirm" to "true"))
        assertEquals(422, workspace(save).status)
        assertEquals(422, workspace(change.copy(id = "$key:repot_growth:${Uuid.random()}")).status)
        response = """{"saved":true}"""
        assertEquals(200, workspace(save.copy(values = save.values + ("previous" to "recover"))).status)
        val returned = Query("serverChangePot", "$key:return:${Uuid.random()}", save = true, values = mapOf("confirm" to "true"))
        assertEquals(200, workspace(returned).status)
    }

    @Test fun stageAndWaterEditorsRequireExplicitConfirmationAndIdentifiedBalances() = connected {
        val plant = Uuid.random().toString()
        val key = "qty:" + Uuid.random() + ":" + Uuid.random() + ":ml"
        val query = Query("serverFertilizePlant", "$plant:12:8:watered:" + Uuid.random())
        val initial = mapOf("water_liters" to "2", "comment" to "", "confirm" to "false", key to "1.25")
        response = """{"values":${Json.encodeToString(initial)}}"""
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(query) }.status)
        response = """{"subjects":{"$key":"Item · Storage · 20 ml"},"values":${Json.encodeToString(initial)}}"""
        val fields = workspace(query).panel!!.fields
        assertEquals("Item · Storage · 20 ml", fields.single { it.key == key }.subject)
        val save = query.copy(save = true, values = initial)
        assertEquals(422, workspace(save).status)
        response = """{"saved":true}"""
        val confirmed = save.copy(values = initial + ("confirm" to "true"))
        assertEquals(422, workspace(confirmed.copy(screen = "serverWaterPlant")).status)
        assertEquals(422, workspace(confirmed.copy(screen = "serverRecordStage")).status)
        assertEquals(200, workspace(confirmed).status)
        assertEquals(3, submissions.size)
        val stage = Query("serverRecordStage", "$plant:13:8:repot_growth:" + Uuid.random())
        response = """{"rows":[{"label":"plantEvent_repot_growth","badge":"growth"}],"values":{"comment":"","confirm":"false"}}"""
        assertEquals("plantEvent_repot_growth", workspace(stage).panel!!.rows.single().label)
    }

    @Test fun transferRequiresBothLocationsAndControlSettingsAcceptAnOptionalTimer() = connected {
        val id = Uuid.random().toString()
        val move = Query("serverTransferStock", "$id:5:" + Uuid.random() + ":" + Uuid.random() + ":" + Uuid.random())
        response = """{"values":{"quantity":"","reason":""}}"""
        assertEquals(2, workspace(move).panel!!.fields.size)
        assertEquals(422, workspace(move.copy(id = move.id.substringBeforeLast(':'))).status)
        val pump = Query("serverPumpSettings", "$id:0123456789abcdef:home_assistant:" + "a".repeat(32))
        response = """{"values":{"mode":"auto","seconds":"","confirm":"false"}}"""
        val editor = workspace(pump).panel!!.fields
        assertEquals(listOf("mode", "seconds", "confirm"), editor.map { it.key })
        response = """{"saved":true}"""
        val save = pump.copy(save = true, values = mapOf("mode" to "auto", "seconds" to "", "confirm" to "true"))
        assertEquals(422, workspace(save.copy(id = pump.id.replace("home_assistant", "unchecked"))).status)
        assertEquals(200, workspace(save).status)
        assertEquals(3, submissions.size)
    }

    @Test fun batchCycleAndWateringRequireBothConsentAndASelection() = connected {
        val key = "plant_" + Uuid.random() + "_13"
        val batch = "zone:" + Uuid.random() + ":" + Uuid.random() + ":4"
        for (request in listOf(Query("serverWaterBatch", batch), Query("serverActionBatch", "$batch:harvest"))) {
            val fields = mutableMapOf("comment" to "", "confirm" to "true", key to "false")
            if (request.screen == "serverWaterBatch") fields.putAll(mapOf("with_products" to "false", "water_liters" to ""))
            assertEquals(422, workspace(request.copy(save = true, values = fields)).status)
            fields[key] = "true"
            assertEquals(422, workspace(request.copy(save = true, values = fields + ("confirm" to "false"))).status)
            assertEquals(200, workspace(request.copy(save = true, values = fields)).status)
        }
        assertEquals(2, submissions.size)
    }

    @Test fun browserLinksAreLocalConstantsAndIgnoreRemoteDestinations() = connected {
        response = """{"subject":"https://other.example/","webPath":"//other.example/path","rows":[]}"""
        assertEquals("/settings/connections/email", workspace(Query("serverConnection", "mail")).panel!!.webPath)
        assertEquals("", workspace(Query("serverConnection", "other")).panel!!.webPath)
        assertEquals("/integrations/home-assistant", workspace(Query("serverSource", "home_assistant:abc")).panel!!.webPath)
        assertEquals("", workspace(Query("serverInbox")).panel!!.webPath)
    }

    @Test fun neverDispatchLocalCommandsOrUnconfirmedActions() = connected {
        assertEquals(422, workspace(Query("deletePlant")).status)
        assertEquals(422, workspace(Query("serverHome", id = "../local")).status)
        val revoke = Query("serverRemoveDevice", Uuid.random().toString(), save = true)
        assertEquals(422, workspace(revoke.copy(values = mapOf("confirm" to "false"))).status)
        val remove = revoke.copy(screen = "serverRemoveCare")
        assertEquals(422, workspace(remove.copy(values = mapOf("confirm" to "false"))).status)
        assertTrue(submissions.isEmpty())
        assertEquals(200, workspace(remove.copy(values = mapOf("confirm" to "true"))).status)
        response = """{"rows":[{"screen":"deletePlant"}]}"""
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(Query("serverHome")) }.status)
        response = """{"values":{"password":"secret"}}"""
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(Query("serverAccount")) }.status)
        response = """{"rows":[]}"""
        assertEquals(502, assertFailsWith<SyncFailure> { workspace(revoke.copy(values = mapOf("confirm" to "true"))) }.status)
    }
}

package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val supportedDomains = mapOf(
    "light" to setOf("light", "switch"), "outlet" to setOf("switch"),
    "fan" to setOf("fan", "switch"), "humidifier" to setOf("humidifier", "switch"),
    "dehumidifier" to setOf("humidifier", "switch"), "pump" to setOf("switch"),
)

private data class Snapshot(val site: String, val name: String, val kind: String, val start: Long?, val end: Long?) {
    val hours: String get() = if (start == null || end == null) "" else "${start.clockTime()} – ${end.clockTime()}"
}

@Serializable private class SwitchState(val entity_id: String, val state: String)
private val stateJson = Json { ignoreUnknownKeys = true }

private class SessionControl(
    val asset: Snapshot, val origin: String, val entity: String, private val token: String,
) {
    val session = kotlin.uuid.Uuid.random().toString()
    var armed = false
    var lastDay = ""
    var lastMinute = -1L
    var state = "desktopUnknown"
    var updated: Long? = null

    suspend fun apply(transport: () -> HttpClientEngine, target: Boolean?, check: () -> Unit) {
        state = "desktopUnknown"
        updated = null
        val engine = transport()
        try {
            HttpClient(engine) {
                followRedirects = false
                install(HttpTimeout) { requestTimeoutMillis = 5000 }
            }.use { client ->
                suspend fun read(): Boolean {
                    check()
                    val data = client.prepareGet("$origin/api/states/$entity") { bearerAuth(token) }.execute {
                        stateJson.decodeFromString<SwitchState>(it.bounded(65536))
                    }
                    require(data.entity_id == entity && data.state in setOf("on", "off"))
                    return data.state == "on"
                }
                var current = read()
                if (target != null && target != current) {
                    check()
                    val service = if (target) "turn_on" else "turn_off"
                    val domain = entity.substringBefore('.')
                    client.preparePost("$origin/api/services/$domain/$service") {
                        bearerAuth(token)
                        contentType(ContentType.Application.Json)
                        setBody(Json.encodeToString(mapOf("entity_id" to entity)))
                    }.execute { it.bounded(262144) }
                    // A transport acknowledgement is not proof of the final state. Never toggle or retry the write.
                    for (attempt in 0..2) {
                        if (attempt != 0) delay(350)
                        current = read()
                        if (current == target) break
                    }
                    if (current != target) invalid("desktopNotConfirmed")
                }
                state = if (current) "desktopIsOn" else "desktopIsOff"
                updated = kotlin.time.Clock.System.now().toEpochMilliseconds()
            }
        } finally {
            engine.close()
        }
    }

    private suspend fun HttpResponse.bounded(limit: Int): String {
        if (status.value != 200) invalid("desktopUnavailable")
        val bytes = bodyAsChannel().readBuffer(limit.toLong() + 1).readByteArray()
        if (bytes.size > limit) invalid("desktopUnavailable")
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }
}

/** Only the local Desktop bridge can enter this controller. Neither a restored plan nor a guest can arm it. */
internal class DesktopControls(private val transport: () -> HttpClientEngine) {
    private val controls = mutableMapOf<Pair<String, String>, SessionControl>()
    private val mutex = Mutex()

    fun needsTick(): Boolean {
        if (!mutex.tryLock()) return false
        return try { controls.isNotEmpty() } finally { mutex.unlock() }
    }

    private fun snapshot(db: ProfileDatabase, id: String): Snapshot? {
        val q = db.workspaceQueries
        val asset = q.asset(id).executeAsOneOrNull() ?: return null
        if (asset.enabled != 1L || asset.kind !in supportedDomains) return null
        val window = q.windowForAsset(id).executeAsOneOrNull()
        return Snapshot(asset.site_id, asset.name, asset.kind, window?.start_minute, window?.end_minute)
    }

    fun decorate(db: ProfileDatabase, query: RecordRequest.Workspace, result: RecordResult): RecordResult {
        val panel = result.panel ?: return result
        if (query.screen !in setOf("device", "window") || query.page != 1 || query.search.isNotEmpty() ||
            snapshot(db, query.id) == null) return result
        return result.copy(panel = panel.copy(rows = panel.rows + link("desktopControl", "desktopControl", query.id)))
    }

    suspend fun handle(profile: String, db: ProfileDatabase, query: RecordRequest.Workspace, check: () -> Unit): RecordResult {
        if (!mutex.tryLock()) return RecordResult(409, error = "busy")
        return try {
            check()
            if (query.screen == "desktopControlTick") {
                tick(profile, db, query.id, check)
            } else {
                val id = query.id.substringBefore(':')
                val key = profile to id
                val asset = snapshot(db, id) ?: run { controls.remove(key); missing() }
                val control = controls[key]?.takeIf { it.asset == asset }
                if (control == null) controls.remove(key)
                if (query.screen !in setOf("desktopControl", "desktopConnect") &&
                    query.id.substringAfter(':', "") != control?.session) invalid("equipmentChanged")
                if (query.screen == "desktopControl") menu(asset, control, id)
                else editor(key, asset, control, query) {
                    check()
                    if (snapshot(db, id) != asset) invalid("equipmentChanged")
                }
            }
        } catch (e: LocalFailure) {
            RecordResult(e.status, error = e.code)
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) RecordResult(504, error = "desktopUnavailable")
            else throw e
        } catch (_: Exception) {
            RecordResult(502, error = "desktopUnavailable")
        } finally {
            mutex.unlock()
        }
    }

    private fun menu(asset: Snapshot, control: SessionControl?, id: String): RecordResult {
        val rows = buildList {
            add(Row("desktopControlHint"))
            if (control == null) {
                add(link("desktopConnect", "desktopConnect", id))
            } else {
                val handle = "$id:${control.session}"
                add(Row(control.state, control.entity, control.origin, at = control.updated))
                add(link("desktopRead", "desktopRead", handle))
                add(link("desktopOn", "desktopOn", handle))
                add(link("desktopOff", "desktopOff", handle))
                if (asset.hours.isNotEmpty() && asset.kind != "pump") {
                    val action = if (control.armed) "desktopDisarm" else "desktopArm"
                    add(Row(action, detail = asset.hours, screen = action, id = handle))
                }
                add(link("desktopDisconnect", "desktopDisconnect", handle))
            }
        }
        return RecordResult(200, panel = Panel("desktopControl", asset.name, rows))
    }

    private suspend fun editor(
        key: Pair<String, String>, asset: Snapshot, control: SessionControl?,
        query: RecordRequest.Workspace, check: () -> Unit,
    ): RecordResult {
        val action = query.screen
        val fields = buildList {
            if (action == "desktopConnect") {
                if (control != null || controls.size >= 50) invalid("equipmentChanged")
                add(Field("origin", "desktopOrigin", required = true))
                add(Field("entity", "desktopEntity", required = true))
                add(Field("token", "desktopToken", "password", required = true))
            } else if (control == null) invalid("equipmentChanged")
            add(Field("confirm", "serverConfirm", "toggle", "false"))
        }
        val timer = action in setOf("desktopArm", "desktopDisarm")
        if (timer && (asset.kind == "pump" || asset.hours.isEmpty())) invalid()
        if (!query.save) {
            val rows = buildList {
                if (control != null) add(Row(name = control.entity, detail = control.origin))
                if (timer) add(Row("desktopTimerHint", detail = asset.hours, warning = true))
                if (action == "desktopOn" && asset.kind == "pump") add(Row("desktopPumpHint", warning = true))
                if (action == "desktopConnect") add(Row("desktopControlHint"))
            }
            return RecordResult(200, panel = Panel(action, asset.name, rows, fields, action))
        }
        val values = query.values
        if (values.keys != fields.map { it.key }.toSet() || values["confirm"] != "true") invalid()
        when (action) {
            "desktopConnect" -> {
                val address = try { instanceOrigin(values.getValue("origin")).toString().trimEnd('/') }
                    catch (_: IllegalArgumentException) { invalid("desktopControlInput") }
                val entity = values.getValue("entity").trim()
                val token = values.getValue("token").trim()
                if (!entity.matches(Regex("[a-z]+\\.[a-z0-9_]{1,160}")) ||
                    entity.substringBefore('.') !in supportedDomains.getValue(asset.kind) ||
                    !token.matches(Regex("[A-Za-z0-9._~-]{1,2048}"))) invalid("desktopControlInput")
                if (controls.values.any { it.origin == address && it.entity == entity }) invalid("desktopDuplicate")
                val next = SessionControl(asset, address, entity, token)
                next.apply(transport, null, check)
                check()
                controls[key] = next
            }
            "desktopDisconnect" -> controls.remove(key)
            "desktopArm", "desktopDisarm" -> control!!.armed = action == "desktopArm"
            "desktopOn", "desktopOff", "desktopRead" -> control!!.apply(transport, when (action) {
                "desktopOn" -> true
                "desktopOff" -> false
                else -> null
            }, check)
            else -> invalid()
        }
        return RecordResult(200)
    }

    private suspend fun tick(profile: String, db: ProfileDatabase, stamp: String, check: () -> Unit): RecordResult {
        if (!stamp.matches(Regex("[0-9]{8}(?:[01][0-9]|2[0-3])[0-5][0-9]"))) invalid()
        val day = stamp.take(8)
        val minute = stamp.substring(8, 10).toLong() * 60 + stamp.takeLast(2).toLong()
        var failed = false
        for ((key, control) in controls.toMap()) {
            if (key.first != profile) continue
            check()
            if (snapshot(db, key.second) != control.asset) {
                controls.remove(key)
                continue
            }
            if (!control.armed || (day == control.lastDay && minute <= control.lastMinute)) continue
            val target = when (minute) {
                control.asset.start -> true
                control.asset.end -> false
                else -> continue
            }
            control.lastDay = day
            control.lastMinute = minute
            try {
                control.apply(transport, target) {
                    check()
                    if (snapshot(db, key.second) != control.asset) invalid("equipmentChanged")
                }
            } catch (e: CancellationException) {
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                failed = true
            } catch (_: Exception) {
                failed = true
            }
        }
        return if (failed) RecordResult(502, error = "desktopNotConfirmed") else RecordResult(200)
    }
}

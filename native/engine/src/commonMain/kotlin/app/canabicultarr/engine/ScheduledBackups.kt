package app.canabicultarr.engine

import app.cash.sqldelight.db.SqlDriver
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val DAY = 86_400_000L
private const val KEEP = 3
private val scheduleLock = Mutex()

@Serializable
data class BackupSchedule(val days: Int, val archives: List<Long>, val due: Boolean)

@Serializable
private data class ScheduleIndex(
    val days: Int = 0, val archives: List<Long> = emptyList(), val pending: Long? = null,
) {
    init {
        require(pending == null || (pending in 1..253402300799999L && pending !in archives))
        require(days in setOf(0, 1, 7) && archives.size <= KEEP &&
            archives.all { it in 1..253402300799999L } && archives.zipWithNext().all { (a, b) -> a > b })
    }

    fun status(now: Long) = BackupSchedule(days, archives, days != 0 &&
        (archives.isEmpty() || now - archives.first() >= days * DAY))
}

private fun readIndex(folder: Path): ScheduleIndex {
    val index = Path(folder, "index.json")
    val files = SystemFileSystem
    val info = files.metadataOrNull(index) ?: return ScheduleIndex()
    check(info.isRegularFile && info.size in 1..1024 && files.resolve(index).let { it.parent == folder && it.name == index.name })
    val current = files.source(index).buffered().use {
        Json.decodeFromString<ScheduleIndex>(it.readByteArray(info.size.toInt()).decodeToString())
    }
    // A force-quit may leave either an unfinished export or an obsolete fourth archive.
    val pending = current.pending ?: return current
    files.delete(Path(folder, "$pending.cana"), mustExist = false)
    return current.copy(pending = null).also { it.commit(folder) }
}

private fun ScheduleIndex.commit(folder: Path) {
    val files = SystemFileSystem
    val tmp = Path(folder, "${Uuid.random()}.tmp")
    try {
        files.sink(tmp).buffered().use { it.write(Json.encodeToString(this).encodeToByteArray()) }
        files.atomicMove(tmp, Path(folder, "index.json"))
    } finally {
        files.delete(tmp, mustExist = false)
    }
}

// OS vaults hold the password. Only the cadence and successful archive dates live in the profile.
internal fun BackupRequest.schedule(
    root: Path, destination: Path, open: () -> SqlDriver, cancelled: () -> Boolean,
    now: Long = Clock.System.now().toEpochMilliseconds(),
): LocalResult<BackupSchedule> {
    if (!scheduleLock.tryLock()) return LocalResult(409, error = "busy")
    try {
        fun checkCancelled() { if (cancelled()) throw CancellationException() }
        // An explicit stop follows removal of the vault entry. Finish it even if the UI just closed.
        if (operation != "scheduleOff") checkCancelled()
        if (!root.isAbsolute || !destination.isAbsolute) invalid()
        if (operation == "scheduleStatus" && !SystemFileSystem.exists(Path(root, "automatic-backups"))) {
            return LocalResult(200, listOf(ScheduleIndex().status(now)))
        }
        val folder = root.profileDirectory("automatic-backups")
        val current = readIndex(folder)
        val state = current.status(now)
        fun archive(date: Long) = Path(folder, "$date.cana")
        val next = when {
            operation == "scheduleStatus" -> current
            operation == "scheduleOff" -> current.copy(days = 0).also { it.commit(folder) }
            operation.startsWith("scheduleCopy:") -> {
                val date = operation.substringAfter(':').toLongOrNull() ?: invalid()
                if (date !in current.archives) missing()
                copyBackup(folder, archive(date), destination, ::checkCancelled)
                current
            }
            else -> {
                val days = when (operation) {
                    "scheduleDaily" -> 1
                    "scheduleWeekly" -> 7
                    "scheduleTick" -> if (!state.due) return LocalResult(200, listOf(state)) else current.days
                    else -> invalid()
                }
                if (operation != "scheduleTick" && current.days != 0) throw LocalFailure(409, "deviceConflict")
                if (password.isBlank() || password.length !in 12..256 || '\u0000' in password) invalid("transferPasswordLength")
                if (now <= (current.archives.firstOrNull() ?: 0L)) invalid("backupScheduleClock")
                val files = SystemFileSystem
                val output = archive(now)
                if (files.exists(output)) invalid("backupFileExists")
                val updated = ScheduleIndex(days, (listOf(now) + current.archives).take(KEEP), current.archives.getOrNull(KEEP - 1))
                current.copy(pending = now).commit(folder)
                val written = BackupRequest("export", password).execute(root, output, open, cancelled)
                if (written.error != null) return LocalResult(written.status, error = written.error)
                try {
                    checkCancelled()
                    updated.commit(folder)
                } catch (failure: Exception) {
                    files.delete(output, mustExist = false)
                    throw failure
                }
                // Rotate only after a complete export and atomic index replacement.
                updated.pending?.let { date ->
                    try {
                        files.delete(archive(date), mustExist = false)
                    } catch (_: kotlinx.io.IOException) {
                        // The schedule is already active. Retry cleanup before the next operation.
                    }
                }
                updated
            }
        }
        return LocalResult(200, listOf(next.status(now)))
    } catch (failure: LocalFailure) {
        return LocalResult(failure.status, error = failure.code)
    } catch (_: CancellationException) {
        return LocalResult(499, error = "cancelled")
    } catch (_: Exception) {
        return LocalResult(500, error = "storageUnavailable")
    } finally {
        scheduleLock.unlock()
    }
}

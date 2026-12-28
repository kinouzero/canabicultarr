package app.canabicultarr.engine

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import java.io.File
import kotlinx.io.files.Path

class AndroidSites(context: Context, private val profile: ProfileKey = ProfileKey.Default) {
    private val app = context.applicationContext
    private val directory by lazy { profile.directory(app.filesDir.absolutePath) }

    private val databaseName = if (profile.folder.isEmpty()) "native-profile.sqlite" else "native-" + profile.folder + ".sqlite"

    fun exists(): Boolean = app.getDatabasePath(databaseName).isFile

    fun hasTransferBackup() = profile == ProfileKey.Default && File(app.filesDir, PREVIOUS_ARCHIVE).isFile

    fun backup(
        file: File, restore: Boolean, password: String, previous: Boolean = false, cancelled: () -> Boolean,
    ): LocalResult<BackupTotals> {
        if (profile != ProfileKey.Default) return LocalResult(400, error = "invalidProfile")
        val request = BackupRequest(if (restore) "restore" else if (previous) "previous" else "export", password)
        return request.execute(directory, Path(file.absolutePath), ::open, cancelled)
    }

    fun verifyBackup(file: File, password: String, cancelled: () -> Boolean): LocalResult<BackupTotals> {
        if (profile != ProfileKey.Default) return LocalResult(400, error = "invalidProfile")
        return BackupRequest("verify", password).execute(null, Path(file.absolutePath), { driver(null) }, cancelled)
    }

    private companion object { val scheduleLock = Any() }

    fun scheduledBackup(
        operation: String = "scheduleStatus", password: String = "", destination: File? = null,
        cancelled: () -> Boolean = { false },
    ): LocalResult<BackupSchedule> = synchronized(scheduleLock) {
        if (profile != ProfileKey.Default) return LocalResult(400, error = "invalidProfile")
        fun execute(action: String, secret: String = "") = BackupRequest(action, secret).schedule(
            directory, destination?.let { Path(it.absolutePath) } ?: directory, ::open, cancelled,
        )
        val current = execute("scheduleStatus")
        val state = current.data.singleOrNull() ?: return current
        val vault = SessionVault(app, backup = true)
        try {
            when (operation) {
                "scheduleStatus" -> current
                "scheduleTick" -> if (state.due) execute(operation, vault.loadPassword()) else current
                "scheduleDaily", "scheduleWeekly" -> {
                    if (state.days != 0) return LocalResult(409, error = "busy")
                    if (password.isBlank() || password.length !in 12..256) return LocalResult(422, error = "transferPasswordLength")
                    if (vault.exists()) vault.clear()
                    vault.savePassword(password)
                    execute(operation, password).also { if (it.error != null) vault.clear() }
                }
                "scheduleOff" -> {
                    vault.clear()
                    execute(operation)
                }
                else -> execute(operation)
            }
        } catch (_: Exception) {
            LocalResult(500, error = "backupScheduleVault")
        }
    }

    internal fun open() = driver(databaseName)

    private fun driver(name: String?): AndroidSqliteDriver {
        return AndroidSqliteDriver(ProfileDatabase.Schema, app, name,
            callback = object : AndroidSqliteDriver.Callback(ProfileDatabase.Schema) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    db.setForeignKeyConstraintsEnabled(true)
                }
            })
    }

    /** Run on a worker thread. The caller owns cancellation until this operation returns. */
    fun execute(request: SiteRequest, cancelled: () -> Boolean = { false }): SiteResult =
        localSites(request, cancelled, { directory }, ::open)

    fun execute(
        request: RecordRequest,
        attachment: ByteArray? = null,
        cancelled: () -> Boolean = { false },
    ): RecordResult = localCall(cancelled, ::open) { db, checkCancelled ->
        RecordStore(db, directory, checkCancelled).execute(request, attachment)
    }
}

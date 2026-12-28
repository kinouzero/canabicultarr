package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.db.SqlDriver
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

internal const val PREVIOUS_ARCHIVE = "before-transfer.cana"

internal class TransferProfile(root: String, private val open: (ProfileKey) -> SqlDriver) {
    private val directory = Path(root)
    fun media(db: ProfileDatabase) = MediaStore(directory, db.recordsQueries)

    private fun local() = open(ProfileKey.Default)

    fun <T> readWrite(block: (ProfileDatabase) -> T): T {
        val result = localCall({ false }, ::local) { db, _ -> LocalResult(200, listOf(block(db))) }
        result.error?.let { invalid(it) }
        return result.data.single()
    }

    suspend fun withBackup(password: String, transfer: suspend (() -> Unit) -> Unit) {
        if (password.isBlank() || password.length !in 12..256) invalid("transferPasswordLength")
        val staging = Path(directory, "before-transfer-${Uuid.random()}.tmp")
        val files = SystemFileSystem
        val context = currentCoroutineContext()
        val result = BackupRequest("export", password).execute(directory, staging, ::local) { !context.isActive }
        result.error?.let { invalid(it) }
        try {
            // Preserve the last good backup until both profiles and permissions have been rechecked.
            transfer {
                try {
                    files.atomicMove(staging, Path(directory, PREVIOUS_ARCHIVE))
                } catch (_: kotlinx.io.IOException) {
                    invalid("storageUnavailable")
                }
            }
        } finally {
            files.delete(staging, mustExist = false)
        }
    }
}

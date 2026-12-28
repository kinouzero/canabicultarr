package app.canabicultarr.prototype

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import app.canabicultarr.engine.AndroidSites
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal suspend fun checkCopyCancellation() = coroutineScope {
    val source = ByteArray(256 * 1024)
    val job = launch {
        val sink = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                super.write(bytes, offset, length)
                cancel()
            }
        }
        try {
            source.inputStream().copyArchiveTo(sink)
            error("Copy ignored cancellation")
        } finally {
            check(sink.size() in 1 until source.size)
        }
    }
    job.join()
    check(job.isCancelled)
}

internal fun checkScheduledBackup(context: Context, local: AndroidSites) {
    val password = UUID.randomUUID().toString()
    val schedule = File(context.filesDir, "automatic-backups")
    check(!schedule.exists())
    val initial = local.scheduledBackup("scheduleDaily", password).data.single()
    val first = initial.archives.single()
    val key = File(context.noBackupFilesDir, "backup-schedule-v1")
    check(key.exists() && !key.readBytes().decodeToString().contains(password))

    // Age the disposable snapshot, never the device clock.
    check(File(schedule, "$first.cana").renameTo(File(schedule, "1.cana")))
    val index = File(schedule, "index.json")
    index.writeText(index.readText().replace(first.toString(), "1"))
    val reopened = AndroidSites(context)
    check(reopened.scheduledBackup().data.single().due)
    val tick = reopened.scheduledBackup("scheduleTick").data.single()
    check(!tick.due && tick.archives.size == 2)
    check(reopened.scheduledBackup("scheduleTick").data.single() == tick)
    check(reopened.scheduledBackup("scheduleOff").data.single().days == 0 && !key.exists())

    val output = File(context.cacheDir, UUID.randomUUID().toString() + ".cana")
    try {
        check(local.scheduledBackup("scheduleCopy:" + tick.archives.first(), destination = output).status == 200)
        check(local.verifyBackup(output, "") { false }.error == "backupNeedsPassword")
        check(local.verifyBackup(output, password) { false }.data.single().plants == 1L)
    } finally {
        output.delete()
    }
}

// Exercise a content URI owned by the disposable app, without storage permissions.
internal suspend fun transferTestArchive(
    context: Context, local: AndroidSites, archive: File, password: String, action: BackupAction,
) {
    check(Build.VERSION.SDK_INT >= 29)
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "${UUID.randomUUID()}.cana")
        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
    val scratch = File(context.cacheDir, "${UUID.randomUUID()}.cana")
    try {
        fun pickedBytes() = checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
        if (action != BackupAction.Export) checkNotNull(resolver.openOutputStream(uri)).use { it.write(archive.readBytes()) }
        val result = transferBackup(local, resolver, scratch, uri, action, password)
        check(result.status == 200 && result.error == null)
        if (action == BackupAction.Export) archive.writeBytes(pickedBytes())
        check(archive.readBytes().contentEquals(scratch.readBytes()))
        if (action == BackupAction.Verify) {
            val totals = result.data.single()
            check(totals.sites == 1L && totals.plants == 1L && totals.documents == 1L)
            if (password.isNotEmpty() && local.exists()) {
                val wrong = transferBackup(local, resolver, scratch, uri, action, UUID.randomUUID().toString())
                check(wrong.error == "backupInvalid" && wrong.data.isEmpty())
            }
            check(pickedBytes().contentEquals(archive.readBytes()))
        }
    } finally {
        scratch.delete()
        check(resolver.delete(uri, null, null) == 1)
    }
}

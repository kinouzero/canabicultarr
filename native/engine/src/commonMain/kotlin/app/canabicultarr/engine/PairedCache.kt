package app.canabicultarr.engine

import app.canabicultarr.db.SnapshotInfo
import kotlin.time.Instant
import kotlin.uuid.Uuid

// Includes both the authorized directory and the latest journal entries.
private const val MAX_SNAPSHOT_BYTES = 6 * 1024 * 1024
internal const val TRANSFER_BLOCK = 256 * 1024
const val TRANSFER_LIMIT = 2 * 1024 * 1024
internal data class SealedBlock(val offset: Long, val content: ByteArray)

// Keep each encrypted row below Android's SQLite cursor window size.
internal inline fun SnapshotVault.storeBlocks(
    content: ByteArray, context: (Int) -> String, write: (Long, ByteArray) -> Unit,
) {
    for (start in content.indices step TRANSFER_BLOCK) {
        val chunk = content.copyOfRange(start, minOf(start + TRANSFER_BLOCK, content.size))
        write(start.toLong(), seal(context(start), chunk))
    }
}

internal fun SnapshotVault.restore(
    destination: ByteArray,
    blocks: List<SealedBlock>,
    context: (Int) -> String,
): Int {
    var offset = 0
    for (block in blocks) {
        if (block.offset != offset.toLong()) throw SyncFailure(409)
        val bytes = open(context(offset), block.content)
        if (bytes.size != minOf(TRANSFER_BLOCK, destination.size - offset)) throw SyncFailure(409)
        bytes.copyInto(destination, offset)
        offset += bytes.size
    }
    return offset
}

// Uploads require the complete file. Downloads can still use restore to resume a partial copy.
internal fun SnapshotVault.restoreUpload(
    size: Long, blocks: List<SealedBlock>, context: (Int) -> String,
): ByteArray? {
    if (blocks.isEmpty() || size !in 1..TRANSFER_LIMIT.toLong()) return null
    val content = ByteArray(size.toInt())
    return try {
        content.takeIf { restore(it, blocks, context) == it.size }
    } catch (failure: SyncFailure) {
        if (failure.status != 409) throw failure
        null
    }
}

/** The host supplies authenticated encryption bound to this profile. No plaintext fallback. */
internal interface SnapshotVault {
    fun seal(context: String, data: ByteArray): ByteArray
    fun open(context: String, sealed: ByteArray): ByteArray
}

// Only for optional display data. Authorization and writes must still fail on unreadable input.
internal inline fun <T> optionalSnapshot(onDamage: () -> Unit, load: () -> T?): T? = try {
    load()
} catch (failure: SyncFailure) {
    if (failure.status != 409 && failure.status != 413) throw failure
    onDamage()
    null
}

internal val SyncFailure.invalidatesSnapshot: Boolean
    get() = status in listOf(404, 409, 410, 416, 422)

internal class PairedCache(val sync: PairedSync, val vault: SnapshotVault) {
    val scope = sync.scope
    val db = sync.snapshots
    val server = sync.server

    fun current(resource: String): SnapshotInfo? =
        db.snapshotInfo(scope, resource).executeAsOneOrNull()?.takeIf { (it.expires_at ?: 0) > sync.now() }

    fun read(snapshot: SnapshotInfo): ByteArray {
        val size = snapshot.byte_count ?: throw SyncFailure(409)
        if (size !in 1L..MAX_SNAPSHOT_BYTES.toLong()) throw SyncFailure(413)
        val payload = db.transactionWithResult {
            fun slice(offset: Int) = db.snapshotSlice(offset.toLong(), scope, snapshot.resource, snapshot.generation)
                .executeAsOneOrNull()?.content?.takeIf { it.isNotEmpty() && it.size <= size - offset }
                ?: throw SyncFailure(409)

            val first = slice(0)
            if (first.size.toLong() == size) return@transactionWithResult first
            val result = first.copyOf(size.toInt())
            var offset = first.size
            while (offset < result.size) {
                val block = slice(offset)
                block.copyInto(result, offset)
                offset += block.size
            }
            result
        }
        return vault.open("$scope/${snapshot.resource}/${snapshot.directory_version}/${snapshot.expires_at}", payload)
    }

    // Only the latest refresh may change its resource, even after an earlier request resumes.
    inner class Refresh(val resource: String, val access: JournalAccess) {
        private val generation = Uuid.random().toString()
        private val version = if (resource == "files") access.fileVersion ?: access.version else access.version

        init {
            db.transaction {
                db.initialize(scope, resource, generation, version)
                db.beginRefresh(generation, scope, resource)
            }
        }

        fun update(block: () -> Unit) = db.transaction {
            if (db.snapshotInfo(scope, resource).executeAsOneOrNull()?.generation != generation) throw SyncFailure(412)
            block()
        }

        fun publish(data: ByteArray, expiresAt: String = access.expiresAt) {
            val now = sync.now()
            val until = minOf(expiry(access.expiresAt), expiry(expiresAt), now + 86_400_000L)
            if (until <= now) throw SyncFailure(409)
            if (data.size > MAX_SNAPSHOT_BYTES) throw SyncFailure(413)
            val payload = vault.seal("$scope/$resource/$version/$until", data)
            if (payload.size > MAX_SNAPSHOT_BYTES) throw SyncFailure(413)
            if (db.publish(version, now, until, payload, scope, resource, generation).value != 1L) {
                throw SyncFailure(412)
            }
        }

        fun discard() = db.transaction {
            if (db.snapshotInfo(scope, resource).executeAsOneOrNull()?.generation == generation) {
                db.remove(scope, resource)
                if (resource == "files") db.removeParts(scope)
            }
        }
    }

    suspend fun <T> refresh(resource: String, directory: JournalAccess? = null, action: suspend Refresh.() -> T): T {
        val refresh = Refresh(resource, directory ?: sync.access())
        try {
            return refresh.action()
        } catch (failure: SyncFailure) {
            when {
                failure.denied -> sync.clearDownloads()
                failure.status == 413 && (resource == "stock" || resource == "gallery") -> refresh.discard()
                failure.invalidatesSnapshot -> refresh.discard()
            }
            throw failure
        }
    }

    private fun expiry(value: String) = Instant.parseOrNull(value)?.toEpochMilliseconds() ?: throw SyncFailure(502)
}

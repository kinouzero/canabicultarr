@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import app.cash.sqldelight.driver.native.inMemoryDriver
import co.touchlab.sqliter.DatabaseConfiguration
import kotlin.native.CName
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlinx.cinterop.*
import kotlinx.io.files.Path

internal fun CPointer<ByteVar>?.readUtf8(limit: Int = 4096): String? {
    if (this == null) return null
    for (length in 0..limit) {
        if (this[length] == 0.toByte()) {
            return try {
                readBytes(length).decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                null
            }
        }
    }
    return null
}

internal fun String.isAbsoluteDirectory() = when (Platform.osFamily) {
    OsFamily.WINDOWS -> length >= 3 && first().isLetter() && this[1] == ':' && this[2] in "\\/"
    else -> startsWith('/')
}

internal fun profileDriver(path: String) =
    NativeSqliteDriver(ProfileDatabase.Schema, "profile.sqlite", onConfiguration = { config ->
        config.copy(extendedConfig = config.extendedConfig.copy(basePath = path, foreignKeyConstraints = true))
    })

private val desktopControls by lazy { DesktopControls(::connectionTransport) }

private fun runRequest(
    directory: String?,
    key: ProfileKey?,
    input: String?,
    attachment: CPointer<ByteVar>?,
    size: Int,
    cancelled: () -> Boolean,
): String {
    fun failure(status: Int, code: String) = wire.encodeToString(SiteResult(status, error = code))
    if (directory == null || !directory.isAbsoluteDirectory() || input == null) {
        return failure(400, "invalidRequest")
    }
    if (key == null) return failure(400, "invalidProfile")
    val request = try {
        wire.decodeFromString<LocalRequest>(input)
    } catch (_: IllegalArgumentException) {
        return failure(400, "invalidRequest")
    }
    if (size !in 0..MAX_MEDIA_BYTES || (attachment == null) != (size == 0) ||
        (size > 0 && request !is RecordRequest.AddEntry && request !is RecordRequest.AddDocument &&
            request !is RecordRequest.AddPhoto && request !is RecordRequest.ReplaceDocument)
    ) return failure(422, "invalidMedia")

    val path by lazy { key.directory(directory) }
    fun open() = profileDriver(path.toString())
    return when (request) {
        is SiteRequest -> wire.encodeToString(localSites(request, cancelled, { path }, ::open))
        is RecordRequest -> {
            val desktop = Platform.osFamily != OsFamily.IOS
            val workspace = (request as? RecordRequest.Workspace)?.takeIf { desktop && key.folder.isEmpty() }
            if (workspace?.screen == "desktopControlTick" && !desktopControls.needsTick()) {
                return wire.encodeToString(RecordResult(200))
            }
            val result = localCall(cancelled, ::open) { db, checkCancelled ->
                if (workspace != null && workspace.screen.startsWith("desktop")) {
                    kotlinx.coroutines.runBlocking {
                        desktopControls.handle(path.toString(), db, workspace, checkCancelled)
                    }
                } else {
                    val response = RecordStore(db, path, checkCancelled).execute(
                        request, attachment?.readBytes(size), deviceSchedules = desktop,
                    )
                    if (workspace != null && !workspace.save) desktopControls.decorate(db, workspace, response) else response
                }
            }
            wire.encodeToString(result)
        }
    }
}

@CName("cana_v1_execute")
fun execute(
    directory: CPointer<ByteVar>?,
    request: CPointer<ByteVar>?,
    cancelled: CPointer<CFunction<(COpaquePointer?) -> Int>>?,
    context: COpaquePointer?,
): CPointer<ByteVar>? = executeProfile(directory, null, request, null, 0, cancelled, context)

@CName("cana_v1_profile")
fun executeProfile(
    directory: CPointer<ByteVar>?,
    profile: CPointer<ByteVar>?,
    request: CPointer<ByteVar>?,
    attachment: CPointer<ByteVar>?,
    size: Int,
    cancelled: CPointer<CFunction<(COpaquePointer?) -> Int>>?,
    context: COpaquePointer?,
): CPointer<ByteVar>? = try {
    val scope = if (profile == null) ProfileKey.Default else profile.readUtf8(128)?.let(ProfileKey::parse)
    val result = runRequest(directory.readUtf8(), scope, request.readUtf8(limit = 32 * 1024), attachment, size) {
        cancelled != null && cancelled(context) != 0
    }
    val bytes = result.cstr
    bytes.place(nativeHeap.allocArray(bytes.size))
} catch (_: Throwable) {
    // An exception must never unwind into the caller's runtime.
    null
}

@CName("cana_v1_backup")
fun backup(
    directory: CPointer<ByteVar>?,
    archive: CPointer<ByteVar>?,
    request: CPointer<ByteVar>?,
    cancelled: CPointer<CFunction<(COpaquePointer?) -> Int>>?,
    context: COpaquePointer?,
): CPointer<ByteVar>? = try {
    val root = directory.readUtf8()?.takeIf { it.isAbsoluteDirectory() }
    val path = archive.readUtf8()?.takeIf { it.isAbsoluteDirectory() }
    val command = try {
        request.readUtf8()?.let { wire.decodeFromString<BackupRequest>(it) }
    } catch (_: IllegalArgumentException) {
        null
    }
    val isCancelled = { cancelled != null && cancelled(context) != 0 }
    val reply = when {
        root == null || path == null || command == null ->
            wire.encodeToString(LocalResult<BackupTotals>(400, error = "invalidRequest"))
        command.operation.startsWith("schedule") -> wire.encodeToString(
            command.schedule(Path(root), Path(path), { profileDriver(root) }, isCancelled)
        )
        command.operation == "verify" -> wire.encodeToString(command.execute(null, Path(path), {
            inMemoryDriver(ProfileDatabase.Schema, DatabaseConfiguration.Extended(foreignKeyConstraints = true))
        }, isCancelled))
        else -> wire.encodeToString(command.execute(ProfileKey.Default.directory(root), Path(path), { profileDriver(root) }, isCancelled))
    }
    val bytes = reply.cstr
    bytes.place(nativeHeap.allocArray(bytes.size))
} catch (_: Throwable) {
    null
}

@CName("cana_v1_free")
fun freeResponse(buffer: CPointer<ByteVar>?) {
    if (buffer != null) nativeHeap.free(buffer)
}

@CName("cana_v1_image")
fun inspectPixels(rgba: CPointer<ByteVar>?, size: Int, width: Int, height: Int, analyzeHeads: Int): CPointer<ByteVar>? {
    if (rgba == null || analyzeHeads != 1 || !validImageSize(width, height, size)) return null
    return try {
        val sample = inspectImage(rgba.readBytes(size), width, height, analyzeHeads = true)
        val bytes = wire.encodeToString(sample).cstr
        bytes.place(nativeHeap.allocArray(bytes.size))
    } catch (_: Throwable) {
        null
    }
}

@CName("cana_v1_estimate")
fun estimateSignal(signal: Double, baseline: Double, reference: Double) = estimateLight(signal, baseline, reference)

@CName("cana_v1_ble_channels")
fun bleChannelList(): CPointer<ByteVar>? = try {
    val bytes = wire.encodeToString(bleChannels).cstr
    bytes.place(nativeHeap.allocArray(bytes.size))
} catch (_: Throwable) {
    null
}

@CName("cana_v1_ble_value")
fun bleValue(characteristic: Int, value: CPointer<ByteVar>?, size: Int): Double {
    if (value == null || size !in 1..2) return Double.NaN
    return decodeBleValue(characteristic, value.readBytes(size)) ?: Double.NaN
}

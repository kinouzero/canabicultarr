@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package app.canabicultarr.engine

import io.ktor.client.engine.HttpClientEngine
import kotlin.native.CName
import kotlinx.cinterop.*
import kotlinx.coroutines.runBlocking

internal expect fun connectionTransport(): HttpClientEngine

@CName("cana_v1_check_update")
fun checkUpdate(version: CPointer<ByteVar>?): CPointer<ByteVar>? = try {
    val installed = version.readUtf8(128).orEmpty()
    val result = runBlocking { nativeReleases.check(installed, ::connectionTransport) }
    val bytes = wire.encodeToString(result).cstr
    bytes.place(nativeHeap.allocArray(bytes.size))
} catch (_: Throwable) {
    null
}

@CName("cana_v1_connection")
fun connection(
    root: CPointer<ByteVar>?,
    request: CPointer<ByteVar>?,
): CPointer<ByteVar>? = connect(root, request, null, 0)

@CName("cana_v1_connection_photo")
fun connectionPhoto(
    root: CPointer<ByteVar>?, request: CPointer<ByteVar>?, photo: CPointer<ByteVar>?, size: Int,
): CPointer<ByteVar>? = if (photo == null || size !in 1..TRANSFER_LIMIT) null else connect(root, request, photo, size)

private fun connect(
    root: CPointer<ByteVar>?, request: CPointer<ByteVar>?, photo: CPointer<ByteVar>?, size: Int,
): CPointer<ByteVar>? = try {
    val directory = root.readUtf8()
    val input = request.readUtf8(32 * 1024)
    val command = input?.let { wire.decodeFromString<ConnectionCommand>(it) }
    if (directory == null || !directory.isAbsoluteDirectory() || command == null) {
        null
    } else {
        val result = runBlocking {
            command.execute(::connectionTransport, photo?.readBytes(size), directory) { key ->
                profileDriver(key.directory(directory).toString())
            }
        }
        val bytes = wire.encodeToString(result).cstr
        bytes.place(nativeHeap.allocArray(bytes.size))
    }
} catch (_: Throwable) {
    // No exception or diagnostic containing credentials may cross the C boundary.
    null
}

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import kotlin.native.CName
import kotlin.uuid.Uuid
import kotlinx.cinterop.*
import kotlinx.serialization.json.Json

@CName("cana_v1_host")
fun host(
    directory: CPointer<ByteVar>?,
    site: CPointer<ByteVar>?,
    local: Int,
    request: CPointer<ByteVar>?,
): CPointer<ByteVar>? = try {
    val root = directory.readUtf8()?.takeIf { it.isAbsoluteDirectory() }
    val siteId = site.readUtf8(36)?.let { Uuid.parseOrNull(it) }
    val input = request.readUtf8(64 * 1024)
    val result = if (root == null || siteId == null || input == null || local !in 0..1) {
        SharingReply(400, error = "invalidRequest")
    } else {
        val driver = profileDriver(root)
        try {
            val db = ProfileDatabase(driver)
            val media = MediaStore(ProfileKey.Default.directory(root), db.recordsQueries)
            SharedSite(db, siteId.toString(), media = media).execute(input, local == 1)
        } finally {
            driver.close()
        }
    }
    val bytes = Json.encodeToString(result).cstr
    bytes.place(nativeHeap.allocArray(bytes.size))
} catch (_: Throwable) {
    null
}

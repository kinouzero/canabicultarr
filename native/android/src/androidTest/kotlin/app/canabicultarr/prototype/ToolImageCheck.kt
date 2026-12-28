package app.canabicultarr.prototype

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import app.canabicultarr.engine.EntryFile
import app.canabicultarr.engine.MAX_MEDIA_BYTES
import app.canabicultarr.engine.TRANSFER_LIMIT
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

private fun checkAmbientLight() {
    check(ambientLux(floatArrayOf()) == null)
    for (invalid in listOf(-1f, Float.NaN, Float.POSITIVE_INFINITY)) {
        check(ambientLux(floatArrayOf(invalid)) == null)
    }
    check(ambientLux(floatArrayOf(0f)) == 0.0)
    val direct = ambientLux(floatArrayOf(340.5f, 1000f))
    check(direct == 340.5)
    check(PpfdReference.create(null, "125") == null)
    check(PpfdReference.create(0.0, "125") == null)
    for (invalid in listOf("", "0", "-1", "nan", "Infinity", "1e999", "1,5,4")) {
        check(PpfdReference.create(direct, invalid) == null)
    }
    val reference = checkNotNull(PpfdReference.create(direct, " 125,5 "))
    check(reference.estimate(null) == null)
    check(reference.estimate(Double.NaN) == null)
    check(reference.estimate(0.0) == 0.0)
    check(reference.estimate(681.0) == 251.0)
}

internal suspend fun checkToolImage(cache: File) {
    checkAmbientLight()
    val source = Bitmap.createBitmap(3200, 800, Bitmap.Config.ARGB_8888)
    source.eraseColor(Color.RED)
    val bytes = ByteArrayOutputStream().use {
        check(source.compress(Bitmap.CompressFormat.PNG, 100, it))
        it.toByteArray()
    }
    check(WorkspacePhoto.read(bytes.copyOf(TRANSFER_LIMIT + 1)) == null)
    check(WorkspacePhoto.read("%PDF-1.4".toByteArray()) == null)
    val draft = WorkspacePhotoDraft()
    check(!draft.ready)
    draft.photo = checkNotNull(WorkspacePhoto.read(bytes))
    check(draft.ready && draft.photo?.bytes === bytes)
    draft.filming = true
    check(!draft.ready)
    val capture = WorkspacePhoto.capture(source, 90)
    draft.photo = capture
    draft.filming = false
    check(draft.ready && capture.bytes.size <= TRANSFER_LIMIT)
    val preview = checkNotNull(WorkspacePhoto.read(capture.bytes)).preview
    check(preview.width == 320 && preview.height == 1280)
    draft.photo = null
    check(!draft.ready)
    val image = decodeToolPhoto(bytes)
    check(image.width == 1280 && image.height == 320)
    val result = image.inspectTrichomes()
    check(result.stage.isEmpty() && result.issue.isNotEmpty() && result.quality.isNotEmpty())
    val portrait = image.fitPhoto(90)
    check(portrait.height == 1280 && portrait.width == 320)
    check(portrait.inspectTrichomes().stage.isEmpty())
    val jpeg = File.createTempFile("orientation", ".jpg", cache)
    try {
        jpeg.outputStream().use { check(source.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        ExifInterface(jpeg.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val thumbnail = decodeFilePreview(jpeg.absolutePath, 384)
        check(thumbnail.width == 96 && thumbnail.height == 384)
        val rotated = jpeg.readBytes()
        for (decoded in listOf(decodeToolPhoto(rotated), decodeToolPhotoWithBitmapFactory(rotated))) {
            check(decoded.width == 320 && decoded.height == 1280)
        }
    } finally {
        jpeg.delete()
    }
    val malformed = runCatching { decodeToolPhoto(byteArrayOf(1, 2)) }.exceptionOrNull()
    check(malformed is IllegalArgumentException || malformed is java.io.IOException)

    val pdf = File.createTempFile("journal", ".pdf", cache)
    try {
        val document = PdfDocument()
        try {
            for (pageNumber in 1..2) {
                val info = PdfDocument.PageInfo.Builder(210, 420, pageNumber).create()
                val page = document.startPage(info)
                page.canvas.drawColor(if (pageNumber == 1) Color.RED else Color.BLUE)
                document.finishPage(page)
            }
            pdf.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        checkEntryFiles(bytes, pdf.readBytes())
        val (second, count) = renderJournalPage(pdf.absolutePath, 1)
        check(count == 2 && second.width == 640 && second.height == 1280)
        check(second.getPixel(320, 640) == Color.BLUE)
    } finally {
        pdf.delete()
    }
    val path = listOf("entryReview", "entryLibrary", "entryAttach").map { WorkspaceRoute(it, "") }
    check(path.dropLast(path.completedSelectionLevels()).last().screen == "entryReview")
    val cover = listOf("room", "locationCovers", "locationCover").map { WorkspaceRoute(it, "") }
    check(cover.dropLast(cover.completedSelectionLevels()).last().screen == "room")
}

private suspend fun checkEntryFiles(image: ByteArray, pdf: ByteArray) {
    val photo = EntrySource(Uri.parse("content://example/photo"), "a/b/photo.png".pickedBaseName()!!, image.size.toLong(), false)
    val report = EntrySource(Uri.parse("content://example/report"), "report.pdf", null, true)
    val first = readEntryFiles(listOf(report), emptyList()) { pdf.inputStream() }
    val all = first + readEntryFiles(listOf(photo), first) { image.inputStream() }
    check(all.map { it.file } == listOf(EntryFile("report.pdf", pdf.size), EntryFile("photo.png", image.size)))
    check(all.entryBytes().contentEquals(pdf + image))
    check((all - first).entryBytes().contentEquals(image))
    check(emptyList<EntryAttachment>().entryBytes() == null)

    // Rotation while a second picker is open. An old document loses permission before restore.
    val draft = EntrySelection()
    draft.add(listOf(report.uri, photo.uri))
    draft.load { _, _ -> all }
    val restored = EntrySelection.restore(draft.snapshot())
    val extra = Uri.parse("content://example/extra")
    restored.load { _, _ ->
        restored.add(listOf(extra))
        throw SecurityException()
    }
    check(!restored.ready && restored.rows.single().name == report.name && restored.rows.single().error != null)
    restored.load { uris, _ ->
        check(uris == listOf(photo.uri))
        listOf(all.last())
    }
    restored.load { uris, existing ->
        check(uris == listOf(extra) && existing.single().uri == photo.uri)
        listOf(EntryAttachment(extra, "extra.pdf", true, pdf))
    }
    check(restored.next == null && !restored.ready)
    restored.remove(restored.rows.first())
    check(restored.ready && restored.files.entryBytes().contentEquals(image + pdf))

    // Reject oversized selections before opening any stream, even after an earlier pick.
    val tooLarge = EntrySource(photo.uri, photo.name, MAX_MEDIA_BYTES.toLong(), false)
    for (batch in listOf(List(10) { photo }, listOf(tooLarge))) {
        val rejected = runCatching { readEntryFiles(batch, first) { error("Opened an oversized batch") } }
        check(rejected.exceptionOrNull() is IOException)
    }
    val short = EntrySource(report.uri, report.name, 2L, true)
    val stream = pdf.inputStream()
    check(runCatching { readEntryFiles(listOf(short), first) { stream } }.exceptionOrNull() is IOException)
    check(stream.available() == pdf.size - 3 && first.entryBytes().contentEquals(pdf))
}

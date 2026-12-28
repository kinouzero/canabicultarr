package app.canabicultarr.engine

import app.canabicultarr.db.CurrentFile
import app.canabicultarr.db.Local_document
import app.canabicultarr.db.ProfileDatabase

internal fun Local_document.record(media: MediaStore? = null) = Document(
    id, name, mime_type, byte_count, created_at,
    path = if (mime_type.startsWith("image/")) media?.checkedPath(id, byte_count) else null,
    version = revision ?: 1L, title = title, description = description, metadataVersion = metadata_version ?: 0L,
)

internal fun fileSearchKey(title: String, description: String?) = "$title\n${description.orEmpty()}".lowercase()

internal fun String.fileTitle() = validName(160)?.takeUnless { text -> text.any { it.isISOControl() } }

internal fun String.fileDescription() = validName(2000)?.takeUnless { text ->
    text.any { it.isISOControl() && it !in "\r\n\t" }
}

internal class FileVersions(private val db: ProfileDatabase, private val media: MediaStore) {
    private val queries = db.fileVersionsQueries

    private fun current(id: String) = queries.currentFile(id).executeAsOneOrNull()
        ?: throw LocalFailure(409, "fileChanged")

    fun history(request: RecordRequest.DocumentVersions): RecordResult {
        if (request.page < 1) invalid()
        val file = current(request.id)
        val start = (request.page - 1L) * RECORD_PAGE_SIZE
        val rows = when {
            file.series_id != null -> queries.versions(file.series_id, RECORD_PAGE_SIZE + 1, start).executeAsList()
            start == 0L -> listOf(db.recordsQueries.localDocument(file.id).executeAsOne())
            else -> emptyList()
        }
        val documents = rows.take(RECORD_PAGE_SIZE.toInt()).map { it.record(media) }
        return RecordResult(200, documents, hasNext = rows.size > RECORD_PAGE_SIZE)
    }

    fun updateInfo(request: RecordRequest.UpdateDocumentInfo): RecordResult = with(request) {
        val name = title.fileTitle() ?: invalid("fileTitleInvalid")
        val notes = description?.takeUnless { it.isBlank() }?.let {
            it.fileDescription() ?: invalid("fileDescriptionInvalid")
        }
        val file = selected(id, folderId, archived)
        if (metadataVersion != (file.metadata_version ?: 0L) || metadataVersion >= Long.MAX_VALUE - 1) {
            throw LocalFailure(409, "fileChanged")
        }
        val key = fileSearchKey(name, notes)
        if (file.metadata_version == null) {
            queries.insertInfo(id, name, notes, key, 1)
        } else if (queries.updateInfo(name, notes, key, id, metadataVersion).value != 1L) {
            throw LocalFailure(409, "fileChanged")
        }
        RecordResult(200, listOf(db.recordsQueries.localDocument(id).executeAsOne().record(media)))
    }

    private fun selected(id: String, folder: String?, archived: Boolean): CurrentFile {
        val file = current(id)
        if (file.folder_id != folder || (file.archive_id != null) != archived) throw LocalFailure(409, "fileChanged")
        return file
    }

    private fun editable(id: String, folder: String?, archived: Boolean): CurrentFile {
        if (queries.isProtected(id).executeAsOne()) throw LocalFailure(409, "fileProtected")
        return selected(id, folder, archived)
    }

    // The current ID acts as a revision token. Never rewrite a blob held by a reader.
    fun replace(request: RecordRequest.ReplaceDocument, next: Document): Document {
        val old = editable(request.id, request.folderId, archived = false)
        val series = old.series_id ?: old.id
        val revision = (old.revision ?: 1L) + 1
        if (old.series_id == null) queries.recordVersion(old.id, series, 1)
        queries.recordVersion(next.id, series, revision)
        old.folder_id?.let {
            db.foldersQueries.unfile(listOf(old.id))
            db.foldersQueries.placeFile(next.id, it)
        }
        if (old.metadata_version == null) return next.copy(version = revision)
        queries.copyInfo(next.id, old.id)
        return db.recordsQueries.localDocument(next.id).executeAsOne().record()
    }

    fun delete(request: RecordRequest.DeleteDocument): RecordResult {
        val file = editable(request.id, request.folderId, archived = true)
        val series = file.series_id ?: file.id
        db.foldersQueries.restoreFiles(listOf(file.id))
        db.foldersQueries.unfile(listOf(file.id))
        // Only remove the bytes after commit. Interrupted cleanup resumes on the next open.
        queries.queueRemoval(file.id, series)
        queries.deleteSeries(file.id, series)
        return RecordResult(200)
    }
}

package app.canabicultarr.engine

import app.canabicultarr.db.FilePositions
import app.canabicultarr.db.FoldersQueries
import app.canabicultarr.engine.RecordRequest.BrowseFolder
import app.canabicultarr.engine.RecordRequest.DeleteFolder
import app.canabicultarr.engine.RecordRequest.SaveFolder
import app.canabicultarr.engine.RecordRequest.SetDocumentsArchived

internal const val MAX_FOLDER_DEPTH = 64L
private val fileSorts = setOf("newest", "oldest", "name", "size")

internal fun String.fileLabel(limit: Int): String? = validName(limit)?.takeUnless { name ->
    name == "." || name == ".." || name.any { it == '/' || it == '\\' || it.isISOControl() }
}

internal class FileExplorer(private val queries: FoldersQueries, private val media: MediaStore) {
    private fun path(id: String?): List<Folder> {
        if (id == null) return emptyList()
        val folders = queries.folderPath(id, MAX_FOLDER_DEPTH, ::Folder).executeAsList()
        if (folders.isEmpty() || folders.first().parentId != null) invalid("folderInvalid")
        return folders
    }

    fun browse(request: BrowseFolder): RecordResult {
        if (request.page < 1 || request.search.length > 240 || '\u0000' in request.search) invalid()
        if (request.sort !in fileSorts) invalid()
        val mime = when (request.format) {
            "" -> "%"
            "image" -> "image/%"
            "pdf" -> "application/pdf"
            else -> invalid()
        }
        val parent = request.folderId
        val path = path(parent)
        val term = request.search.trim().lowercase()
        val offset = (request.page - 1L) * RECORD_PAGE_SIZE
        val limit = RECORD_PAGE_SIZE + 1
        val rows = mutableListOf<LocalRecord>()
        rows += queries.childFolders(parent, term, limit, offset, ::Folder).executeAsList()
        if (!request.foldersOnly && rows.size < limit) {
            // Folders and files share a page. Count folders only when the page starts among files.
            val start = if (rows.isEmpty() && offset > 0) offset - queries.folderCount(parent, term).executeAsOne() else 0
            val remaining = limit - rows.size
            val documents = if (parent == null && request.sort == "newest") {
                queries.rootFiles(request.archived, mime, term, remaining, start)
            } else {
                queries.orderedFiles(parent, request.archived, mime, term, request.sort, remaining, start)
            }.executeAsList()
            // The extra row only indicates whether there is another page. Don't touch its file.
            documents.take(remaining.toInt() - 1).mapTo(rows) { it.record(media) }
            return RecordResult(200, rows, hasNext = documents.size == remaining.toInt(), folderPath = path)
        }
        return RecordResult(200, rows.take(RECORD_PAGE_SIZE.toInt()), hasNext = rows.size == limit.toInt(), folderPath = path)
    }

    private fun current(id: String, version: Long?): Folder {
        val folder = queries.getFolder(id, ::Folder).executeAsOneOrNull() ?: missing()
        if (folder.version != version) throw LocalFailure(409, "folderConflict")
        return folder
    }

    fun save(request: SaveFolder, now: Long): RecordResult {
        val name = request.name.fileLabel(120) ?: invalid("invalidFolderName")
        if ((request.id == null) != (request.version == null)) invalid()
        val existing = request.id?.let { current(it, request.version) }
        val parent = request.parentId
        if (existing == null || existing.parentId != parent) {
            val destination = path(parent)
            if (destination.any { it.id == request.id }) invalid("folderInvalid")
            val height = if (existing == null) 1L else
                queries.subtreeDepth(existing.id, MAX_FOLDER_DEPTH).executeAsOne().max ?: missing()
            if (destination.size + height > MAX_FOLDER_DEPTH) invalid("folderTooDeep")
        }
        val key = name.lowercase()
        val id = existing?.id ?: idForRecord()
        if (queries.folderNameInUse(parent, key, id).executeAsOne()) throw LocalFailure(409, "folderNameTaken")
        if (existing == null) {
            queries.insertFolder(id, name, parent, 1, now, key)
            return RecordResult(201, listOf(Folder(id, name, parent, 1, now)))
        }
        if (existing.name == name && existing.parentId == parent) return RecordResult(200, listOf(existing))
        if (queries.updateFolder(name, key, parent, id, existing.version).value != 1L) throw LocalFailure(409, "folderConflict")
        return RecordResult(200, listOf(existing.copy(name = name, parentId = parent, version = existing.version + 1)))
    }

    fun delete(request: DeleteFolder): RecordResult {
        val folder = current(request.id, request.version)
        if (queries.notEmpty(folder.id).executeAsOne()) throw LocalFailure(409, "folderNotEmpty")
        if (queries.deleteFolder(folder.id, folder.version).value != 1L) throw LocalFailure(409, "folderConflict")
        return RecordResult(200)
    }

    fun place(id: String, folderId: String) {
        if (queries.getFolder(folderId).executeAsOneOrNull() == null) invalid("folderInvalid")
        queries.placeFile(id, folderId)
    }

    private fun selection(ids: List<String>): List<FilePositions> {
        if (ids.isEmpty() || ids.size > RECORD_PAGE_SIZE || ids.distinct().size != ids.size) invalid("batchChanged")
        val files = queries.filePositions(ids).executeAsList()
        if (files.size != ids.size) missing()
        return files
    }

    fun move(ids: List<String>, source: String?, destination: String?, archived: Boolean? = null): RecordResult {
        val files = selection(ids)
        if (archived != null && files.any { (it.archive_id != null) != archived }) throw LocalFailure(409, "batchChanged")
        if (files.all { it.folder_id == destination }) return RecordResult(200)
        if (files.any { it.folder_id != source }) throw LocalFailure(409, "fileConflict")
        if (destination != null && queries.getFolder(destination).executeAsOneOrNull() == null) invalid("folderInvalid")
        if (source != null) queries.unfile(ids)
        if (destination != null) queries.placeFiles(destination, ids)
        return RecordResult(200)
    }

    fun setArchived(request: SetDocumentsArchived): RecordResult {
        val files = selection(request.ids)
        if (files.any { it.folder_id != request.folderId }) throw LocalFailure(409, "fileConflict")
        val changed = files.filter { (it.archive_id != null) != request.archived }.map { it.id }
        if (changed.isNotEmpty()) {
            if (request.archived) queries.archiveFiles(changed) else queries.restoreFiles(changed)
        }
        return RecordResult(200)
    }
}

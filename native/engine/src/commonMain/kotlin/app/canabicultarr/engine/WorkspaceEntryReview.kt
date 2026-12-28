package app.canabicultarr.engine

/** Original records are immutable. Only the current text is visible outside the local review. */
internal fun WorkspaceController.reviewEntry(): Panel {
    val review = db.journalReviewQueries
    val entry = review.entry(id.substringBefore(':')).executeAsOneOrNull() ?: missing()
    val editable = entry.server_action == null && entry.stage != "archived"
    val revision = entry.revision ?: 0L
    val current = Row("journal", detail = entry.note, at = entry.occurred_at)
    val subject = entry.subject
    val target = id.substringAfter(':', "")
    if (request.screen !in setOf("entryCorrect", "entryAttach") && id != entry.id) invalid()
    fun available(document: String? = null) = review.availableFiles(
        document, now, entry.id, entry.plant_id, if (document == null) term else "",
        if (document == null) limit else 1L, if (document == null) offset else 0L,
    )

    when (request.screen) {
        "entryReview" -> {
            val files = review.linkedFiles(entry.id, entry.plant_id, limit, offset).executeAsList().map {
                Row(name = it.title ?: it.name, detail = it.mime_type, screen = "entryFile", id = it.id)
            }
            return paged("plantHistory", subject, files, buildList {
                add(current)
                if (editable) {
                    add(link("serverCorrectEvent", "entryCorrect", "$id:$revision"))
                    add(link("serverEventFiles", "entryLibrary", id))
                }
                if (revision > 0) add(link("entryRevisions", "entryRevisions", id))
                if (files.isNotEmpty()) add(Row("filesTab"))
            }, search = false)
        }
        "entryRevisions" -> {
            val edits = review.revisions(entry.id, limit, offset).executeAsList().map {
                Row(name = it.note, detail = it.reason, at = it.corrected_at)
            }
            return paged("entryRevisions", subject, edits,
                listOf(Row("entryOriginal", detail = entry.original_note, at = entry.occurred_at)), search = false)
        }
    }

    if (!editable) missing()
    return when (request.screen) {
        "entryCorrect" -> {
            if (target != revision.toString()) throw LocalFailure(409, "entryChanged")
            form("serverCorrectEvent", listOf(
                Field("note", "notes", "notes", entry.note, required = true),
                Field("reason", "serverCorrectionReason", "notes", required = true),
            ), subject, rows = listOf(Row("entryCorrectionHint"))) { values ->
                val note = values.getValue("note").label(2000)
                if (note == entry.note) invalid("entryUnchanged")
                review.correct(entry.id, note, values.getValue("reason").label(500), now)
            }
        }
        "entryLibrary" -> paged("serverEventFiles", subject, available().executeAsList().map {
            Row(name = it.title ?: it.name, detail = it.mime_type, screen = "entryAttach", id = "$id:${it.id}")
        })
        "entryAttach" -> {
            val document = available(target).executeAsOneOrNull() ?: missing()
            form("serverAttachEventFile", listOf(Field("confirm", "guestConfirm", "toggle", "false")),
                subject, listOf(current, Row(name = document.title ?: document.name, detail = document.mime_type),
                    Row("entryFileHint")), action = "serverAttachEventFile") { values ->
                if (values["confirm"] != "true") invalid("invalidWorkspace")
                records.linkPlantFile(entry.plant_id, document.id, entry.id)
            }
        }
        else -> invalid()
    }
}

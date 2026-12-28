package app.canabicultarr.engine

internal fun WorkspaceController.strainArchive(): Panel {
    val archive = db.strainArchiveQueries
    val screen = request.screen
    if (screen == "strainArchive" || screen == "archivedStrains") {
        if (id.isNotEmpty()) invalid()
        val search = term.removePrefix("#")
        val archived = screen == "archivedStrains"
        fun row(key: String, name: String, version: Long) = Row(
            label = "strain", name = name, badge = if (archived) "archived" else "strainActive",
            screen = if (archived) "restoreStrain" else "archiveStrain", id = "$key:$version",
        )
        val rows = if (archived) {
            archive.archived(search, limit, offset, ::row).executeAsList()
        } else {
            records.strains(search, "name", limit, offset) { key, name, _, version, _ -> row(key, name, version) }.executeAsList()
        }
        val links = if (!archived && request.page == 1) listOf(link("archivedStrains", "archivedStrains")) else emptyList()
        return paged(screen, "", rows, links)
    }

    val restore = when (screen) {
        "archiveStrain" -> false
        "restoreStrain" -> true
        else -> invalid()
    }
    val strain = db.localStrainById(id.substringBefore(':'))
    if (id != "${strain.id}:${strain.version}" || strain.version >= Long.MAX_VALUE - 1 ||
        archive.isArchived(strain.id).executeAsOne() != restore
    ) throw LocalFailure(409, "strainConflict")
    val action = if (restore) "serverRestoreStrain" else "serverArchiveStrain"
    val rows = if (restore) emptyList() else listOf(Row("strainArchiveHint"))
    return form(action, listOf(Field("confirm", "guestConfirm", "toggle", "false")), strain.name, rows, action) {
        if (it["confirm"] != "true") invalid()
        db.storeStrain(strain.copy(version = strain.version + 1), strain.version)
        if (restore) archive.restore(strain.id) else archive.archive(strain.id)
    }
}

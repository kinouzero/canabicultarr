package app.canabicultarr.engine

internal fun WorkspaceController.careTypeActions(type: String?): List<Row> {
    if (type == null) return listOf(Row("careTypeReuseHint"))
    val types = db.careTypesQueries
    return buildList {
        val names = types.aliases(type, RECORD_PAGE_SIZE + 1).executeAsList()
        if (names.isNotEmpty()) {
            add(Row("careTypeAliases", detail = names.take(RECORD_PAGE_SIZE.toInt()).joinToString(" · ") +
                if (names.size > RECORD_PAGE_SIZE) " …" else ""))
            add(Row("careTypeReuseHint"))
        }
        if (types.mergeTargets(type, "", 1, 0).executeAsOneOrNull() != null) {
            add(link("mergeCareType", "mergeCareType", type))
        }
        add(link("retireCareType", "retireCareType", type))
    }
}

internal fun WorkspaceController.saveCareType(previous: String?, name: String, key: String) {
    val types = db.careTypesQueries
    if (previous == null) {
        types.releaseName(key)
        q.insertPreset(idForRecord(), "careTypes", name, key, "")
    } else if (previous != name) {
        if (q.otherPreset("careAlias", key, "").executeAsOne()) invalid("careTypeMerged")
        // Invalidate pending deletion and merge confirmations for the old name.
        val next = idForRecord()
        types.renameType(next, name, key, id)
        types.redirectAliases(next, id)
    }
}

internal fun WorkspaceController.retireCareType(): Panel {
    val types = db.careTypesQueries
    fun active(key: String) = q.preset(key, "careTypes").executeAsOneOrNull() ?: missing()
    if (request.screen == "mergeCareType") {
        val source = active(id)
        val rows = types.mergeTargets(id, term, limit, offset).executeAsList().map {
            Row(name = it.name, screen = "retireCareType", id = "$id:${it.id}")
        }
        return paged("careTypeChooseTarget", source.name, rows)
    }

    val source = active(id.substringBefore(':'))
    val target = if (':' in id) active(id.substringAfter(':')) else null
    if (target?.id == source.id) invalid()
    val rows = buildList {
        if (target != null) add(Row("careTypeKeep", name = target.name))
        add(Row(if (target == null) "careTypeDeleteHint" else "careTypeMergeHint", warning = true))
    }
    val action = if (target == null) "retireCareType" else "confirmCareTypeMerge"
    return form(action, emptyList(), source.name, rows, action) {
        if (target == null) {
            types.removeType(source.id)
        } else {
            // Journal entries are historical snapshots. Only future choices use the merged name.
            types.redirectAliases(target.id, source.id)
            types.makeAlias(target.id, source.id)
        }
    }
}

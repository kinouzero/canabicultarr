package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.SaveStrain

internal fun WorkspaceController.guestRemoval(site: String, device: String, plant: Plant): Row? {
    if (plant.stage != "planned" || plant.siteId != site) return null
    val token = db.guestPermissionsQueries.removable(device, plant.id, site).executeAsOneOrNull() ?: return null
    val link = plantRemovalLink(plant)
    return if (token == link.id) link.copy(screen = "guestRemovePlant") else null
}

private fun WorkspaceController.planSignature(strain: String) =
    digest(db.stagePlanQueries.strainRules(strain).executeAsList().sortedBy { it.stage }.toString())

internal fun WorkspaceController.claimStrain(device: String, strain: String) {
    db.guestPermissionsQueries.ownStrain(strain, device, db.localStrainById(strain).version, planSignature(strain))
}

private val guestStrainPages = mapOf(
    "guestArchiveStrain" to "archiveStrain", "guestRestoreStrain" to "restoreStrain",
    "guestStrainPlan" to "strainPlan", "guestStrainRule" to "strainRule",
)

internal fun WorkspaceController.guestContributions(
    site: String, device: String, privileges: Set<GuestPrivilege>,
): RecordResult? {
    val screen = request.screen
    if (screen == "guestRemovePlant") {
        if (GuestPrivilege.REMOVAL !in privileges) missing()
        val plant = plants.get(id.substringBefore(':'))
        if (guestRemoval(site, device, plant)?.id != id) missing()
        return result(removeLocalPlant())
    }
    val local = guestStrainPages[screen]
    if (local == null && screen !in setOf("guestNewStrain", "guestEditStrain", "guestContributions")) return null
    if (GuestPrivilege.STRAINS !in privileges) missing()
    val owners = db.guestPermissionsQueries
    if (screen == "guestContributions") {
        if (id.isNotEmpty() || request.save) invalid()
        val entries = owners.contributions(device, "", site, term.removePrefix("#"), limit, offset).executeAsList()
        return result(paged("guestContributions", siteName(site), entries.map {
            Row(name = it.name, screen = "guestEditStrain", id = "${it.id}:${it.version}",
                badge = if (it.archived == null) "strainActive" else "archived")
        }, listOf(link("addStrain", "guestNewStrain"))))
    }
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    if (screen == "guestNewStrain") {
        if (id.isNotEmpty()) invalid()
        return result(guestStrainForm(device, null))
    }
    val key = id.substringBefore(':')
    if (key.isEmpty()) invalid()
    val owner = owners.contributions(device, key, site, "", 1, 0).executeAsOneOrNull() ?: missing()
    val version = "$key:${owner.version}"
    val stage = id.removePrefix("$version:")
    if (local == "strainRule") {
        if (id != "$version:$stage" || stage !in catalog.configurable) invalid()
    } else if (id != version) throw LocalFailure(409, "strainConflict")

    if (owner.plan_signature != planSignature(key)) throw LocalFailure(409, "strainConflict")
    val archived = owner.archived != null
    if (local == null) {
        val actions = buildList {
            if (!archived) add(link("strainDurations", "guestStrainPlan", version))
            add(if (archived) link("serverRestoreStrain", "guestRestoreStrain", version)
                else link("serverArchiveStrain", "guestArchiveStrain", version))
        }
        return result(guestStrainForm(device, db.localStrainById(key), actions))
    }
    val target = when (local) {
        "strainPlan", "strainRule" -> {
            if (archived) missing()
            if (local == "strainRule") "$key:$stage" else key
        }
        else -> version
    }
    val scoped = request.copy(screen = local, id = target)
    val output = WorkspaceController(db, scoped, now, plants, store, checkCancelled).execute()
    val panel = output.panel
    if (panel == null) {
        claimStrain(device, key)
        return output
    }
    return output.copy(panel = panel.copy(rows = panel.rows.mapNotNull {
        when (it.screen) {
            "" -> it
            "strainRule" -> it.copy(screen = "guestStrainRule", id = "$version:${it.id.substringAfter(':')}")
            else -> null
        }
    }))
}

private fun WorkspaceController.guestStrainForm(device: String, current: Strain?, actions: List<Row> = emptyList()): Panel {
    val traits = current?.traits ?: StrainTraits()
    fun options(vararg keys: String) = keys.map { Option(it, "trait_$it") }
    val fields = listOf(
        nameField(current?.name.orEmpty()),
        choice("classification", "classification", options("indica", "sativa", "hybrid"), traits.classification),
        Field("triploid", "trait_triploid", "toggle", traits.isTriploid.toString()),
        Field("f1", "trait_f1", "toggle", traits.isF1.toString()),
        choice("seedType", "seedType", options("feminized", "regular", "auto"), traits.seedType),
        Field("thc", "thc", value = traits.thc.orEmpty()),
        Field("cbd", "cbd", value = traits.cbd.orEmpty()),
        Field("yield", "theoreticalYield", "number", traits.theoreticalYield.orEmpty()),
        Field("lineage", "lineage", value = traits.lineage.orEmpty()),
        Field("aroma", "aroma", value = traits.aroma.orEmpty()),
        Field("effects", "reportedEffects", value = traits.reportedEffects.orEmpty()),
    )
    return form(if (current == null) "addStrain" else "editStrain", fields, current?.name.orEmpty(), actions) { v ->
        val changed = traits.copy(classification = v["classification"], seedType = v["seedType"],
            isTriploid = v["triploid"] == "true", isF1 = v["f1"] == "true", thc = v["thc"], cbd = v["cbd"],
            theoreticalYield = v["yield"], lineage = v["lineage"], aroma = v["aroma"], reportedEffects = v["effects"])
        val strain = db.saveStrain(SaveStrain(v.getValue("name"), changed, current?.id, current?.version ?: 0L), now)
        claimStrain(device, strain.data.single().id)
    }
}

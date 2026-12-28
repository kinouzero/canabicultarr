package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase

internal enum class GuestPrivilege(val label: String) {
    PLACES("guestManagePlaces"),
    CORRECTIONS("guestCorrectHistory"),
    STOCK("guestEditManagedStock"),
    PRESETS("guestCreatePresets"),
    FILES("guestManageFiles"),
    REMOVAL("guestRemoveDrafts"),
    STRAINS("guestManageStrains"),
}

internal fun ProfileDatabase.revokeGuestPrivileges(device: String) {
    guestPermissionsQueries.clear(device)
    guestPermissionsQueries.clearOwnership(device)
    guestPermissionsQueries.clearFolders(device)
    guestPermissionsQueries.forgetPlants(device)
    guestPermissionsQueries.forgetStrains(device)
}

internal fun ProfileDatabase.guestPrivileges(site: String, device: String, now: Long): Set<GuestPrivilege> {
    val scopes = guestPermissionsQueries.scope(device, site, now).executeAsList()
    return GuestPrivilege.entries.filterTo(mutableSetOf()) { it.name in scopes }
}

// Only exposed from the host's standalone workspace, never from a guest or Laravel panel.
internal fun WorkspaceController.sharedDeviceAccess(): Panel {
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    val site = id.substringBefore(':')
    val grants = db.guestPermissionsQueries
    val devices = grants.managers(site, now).executeAsList()
    if (request.screen == "sharedDevices") {
        if (site != id) invalid()
        return Panel("guestPermissions", siteName(site), listOf(Row("guestPermissionsHint")) + devices.map {
            Row(name = "${it.label} #${it.id.take(8)}", at = it.expires_at,
                screen = "sharedDeviceAccess", id = "$site:${it.id}:${it.resource_revision}")
        })
    }
    val device = devices.singleOrNull { it.id == id.substringAfter(':').substringBefore(':') } ?: missing()
    if (id != "$site:${device.id}:${device.resource_revision}") throw LocalFailure(409, "batchChanged")
    val current = db.guestPrivileges(site, device.id, now)
    val fields = GuestPrivilege.entries.map {
        Field(it.name, it.label, "toggle", (it in current).toString())
    } + Field("confirm", "guestConfirm", "toggle", "false")
    return form("guestPermissions", fields, "${device.label} #${device.id.take(8)}",
        listOf(Row("guestPermissionsReview", name = siteName(site), warning = true))) { values ->
        if (values["confirm"] != "true") invalid()
        val selected = GuestPrivilege.entries.filterTo(mutableSetOf()) { values[it.name] == "true" }
        if (selected != current) {
            grants.clear(device.id)
            if (GuestPrivilege.REMOVAL !in selected) grants.forgetPlants(device.id)
            if (GuestPrivilege.STRAINS !in selected) grants.forgetStrains(device.id)
            if (GuestPrivilege.FILES !in selected) grants.clearFolders(device.id)
            if (GuestPrivilege.PRESETS !in selected) grants.clearOwnership(device.id)
            selected.forEach { grants.allow(device.id, it.name) }
            db.sharingQueries.resourceAccessChanged(device.id)
        }
    }
}

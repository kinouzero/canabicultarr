package app.canabicultarr.engine

internal val deviceScreens = setOf(
    "serverDiscoverRemote", "serverImportRemote", "serverCollectSource", "serverRemoveSource",
    "serverRevokeHttp", "serverLinkMqtt", "serverLinkHttp", "serverScanBluetooth",
    "serverBluetoothResult", "serverPairBluetooth", "serverReadBluetooth", "serverUnpairBluetooth",
    "serverIntegrations", "serverBluetooth", "serverBluetoothDevice", "serverEditSource",
    "serverCommandHistory", "serverEquipmentDue", "serverEquipmentTasks", "serverEquipmentLog",
    "serverPlanTask", "serverPostponeTask", "serverCompleteTask", "serverCancelTask",
    "serverChooseChannelType", "serverAddChannel", "serverEditChannel",
)

private val singleDevice = Regex(uuidPattern)
private val maintenanceId = Regex("$uuidPattern:$uuidPattern:$revision")
private val sourceId = Regex("(?:home_assistant|homebridge|http|mqtt|bluetooth):$uuidPattern:$revision")
private val newChannelId = Regex("$uuidPattern:$uuidPattern:[0-9a-f]{16}")
private val currentChannelId = Regex("$uuidPattern:[0-9a-f]{16}")

internal fun validDeviceScreen(screen: String, id: String): Boolean = when (screen) {
    "serverDiscoverRemote" -> id == "home_assistant" || id == "homebridge"
    "serverImportRemote" -> Regex("(?:home_assistant|homebridge):$uuidPattern").matches(id)
    "serverCollectSource" -> Regex("(?:home_assistant|homebridge):$uuidPattern:$revision").matches(id)
    "serverRemoveSource" -> sourceId.matches(id) && !id.startsWith("bluetooth:")
    "serverRevokeHttp" -> sourceId.matches(id) && id.startsWith("http:")
    "serverLinkMqtt", "serverLinkHttp", "serverScanBluetooth", "serverBluetoothResult" -> singleDevice.matches(id)
    "serverPairBluetooth" -> Regex("$uuidPattern:$uuidPattern:$uuidPattern").matches(id)
    "serverReadBluetooth" -> Regex("$uuidPattern:$revision:$uuidPattern").matches(id)
    "serverUnpairBluetooth" -> Regex("$uuidPattern:$revision").matches(id)
    "serverIntegrations", "serverEquipmentDue", "serverBluetooth" -> id.isEmpty()
    "serverBluetoothDevice", "serverEquipmentTasks", "serverEquipmentLog", "serverCommandHistory",
    "serverPlanTask", "serverChooseChannelType" -> singleDevice.matches(id)
    "serverPostponeTask", "serverCompleteTask", "serverCancelTask" -> maintenanceId.matches(id)
    "serverEditSource" -> sourceId.matches(id)
    "serverAddChannel" -> newChannelId.matches(id)
    "serverEditChannel" -> currentChannelId.matches(id)
    else -> false
}

internal fun deviceWebPath(screen: String, id: String): String = when (screen) {
    "serverScanBluetooth", "serverBluetoothResult", "serverPairBluetooth", "serverReadBluetooth",
    "serverUnpairBluetooth", "serverBluetooth", "serverBluetoothDevice" -> "/integrations/bluetooth"
    "serverLinkMqtt" -> "/integrations/mqtt"
    "serverLinkHttp" -> "/integrations/http/channel/$id"
    "serverDiscoverRemote", "serverImportRemote", "serverCollectSource", "serverRevokeHttp",
    "serverRemoveSource", "serverEditSource" -> when (id.substringBefore(':')) {
        "home_assistant" -> "/integrations/home-assistant"
        "homebridge" -> "/integrations/homebridge"
        "bluetooth" -> "/integrations/bluetooth"
        "mqtt" -> "/integrations/mqtt"
        "http" -> "/integrations/http"
        else -> ""
    }
    "serverChooseChannelType", "serverAddChannel", "serverEditChannel" -> "/hardware/channels"
    "serverCommandHistory", "serverEquipmentTasks", "serverEquipmentLog", "serverEquipmentDue",
    "serverPlanTask", "serverPostponeTask", "serverCompleteTask", "serverCancelTask" -> "/hardware"
    else -> ""
}

internal fun deviceEditor(screen: String, values: Map<String, String>): List<WorkspaceField> {
    if (values.isEmpty()) return emptyList()
    val confirm = WorkspaceField("confirm", "serverConfirm", "toggle")
    val enabled = WorkspaceField("is_enabled", "serverEnabled", "toggle")
    val due = WorkspaceField("due_on", "serverDueDate", required = true)
    return when (screen) {
        "serverLinkMqtt" -> listOf(WorkspaceField("topic", "serverTopic", required = true), confirm)
        "serverImportRemote", "serverCollectSource", "serverRemoveSource", "serverRevokeHttp",
        "serverScanBluetooth", "serverPairBluetooth", "serverReadBluetooth", "serverUnpairBluetooth" -> listOf(confirm)
        "serverEditSource" -> listOf(enabled, confirm)
        "serverCompleteTask", "serverCancelTask" -> listOf(confirm)
        "serverPostponeTask" -> listOf(due, confirm)
        "serverPlanTask" -> listOf(
            WorkspaceField("title", "serverName", required = true), due,
            WorkspaceField("repeat_days", "serverRepeatDays", "number"), confirm,
        )
        "serverAddChannel", "serverEditChannel" -> buildList {
            add(WorkspaceField("name", "serverName", required = true))
            if (screen == "serverAddChannel") add(WorkspaceField("channel_key", "serverChannelKey", required = true))
            add(WorkspaceField("expected_interval_seconds", "serverChannelInterval", "number"))
            add(WorkspaceField("description", "serverDescription", "notes"))
            add(enabled)
            add(confirm)
        }
        else -> emptyList()
    }
}

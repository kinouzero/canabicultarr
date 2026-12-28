package app.canabicultarr.prototype

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.ConnectedStock
import app.canabicultarr.engine.StockAction
import app.canabicultarr.engine.StockChoice
import app.canabicultarr.engine.StockAvailabilityReport
import app.canabicultarr.engine.NamedChoice
import app.canabicultarr.engine.StockTransfer
import org.json.JSONObject

@Composable
internal fun StockPanel(
    stock: ConnectedStock, labels: JSONObject, enabled: Boolean, send: (StockAction, () -> Unit) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    var confirm by remember { mutableStateOf<StockAction?>(null) }
    HorizontalDivider()
    val reported = remember(stock) { stock.availability?.items.orEmpty().mapTo(mutableSetOf()) { it.id } }
    val remaining = remember(stock) { stock.sharedStock.filterNot { it.id in reported } }
    if (remaining.isNotEmpty()) {
        Text(label("sharedBalances"), style = MaterialTheme.typography.titleLarge)
        remaining.forEach { Text(it.name) }
    }
    stock.availability?.let { report ->
        val readOnly = remember(stock) { stock.sharedStock.mapTo(mutableSetOf()) { it.id } }
        StockAvailabilityPanel(report, readOnly, labels, enabled)
    }
    if (stock.enabled) {
        Text(label("serverStock"), style = MaterialTheme.typography.titleLarge)
        val balances = stock.balances
        when {
            balances == null -> OutlinedButton(enabled = enabled, onClick = { send(StockAction("load")) {} }) {
                Text(label("loadStock"))
            }
            balances.isEmpty() -> Text(label("emptyBalances"))
            else -> {
                var selected by remember(stock.transfer) { mutableStateOf(stock.transfer?.id) }
                val target = balances.firstOrNull { it.id == selected }
                val options = remember(balances) { balances.map { StockChoice(it.id, it.label) } }
                ChoicePicker(label("stockTarget"), options, selected, enabled) { selected = it }
                if (target != null) {
                    var quantity by remember(target.id, target.version) { mutableStateOf("") }
                    OutlinedTextField(
                        quantity, { quantity = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = enabled,
                        label = { Text(label("quantity")) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("issue", "receipt").forEach { kind ->
                            Button(enabled = enabled && quantity.isNotBlank(), onClick = {
                                send(StockAction(kind, target.id, target.version, quantity)) { selected = null }
                            }) { Text(label(if (kind == "issue") "stockOut" else "stockIn")) }
                        }
                    }
                    Text(label("stockHint"), style = MaterialTheme.typography.bodySmall)
                    if (stock.canCopy) {
                        HorizontalDivider()
                        Text(label("stockTransferInfo"), style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth(), onClick = {
                            send(StockAction("copyToLocal", target.id, target.version)) {}
                        }) { Text(label("stockTransferPreview")) }
                        if (stock.canUpload) {
                            Text(label("stockUploadInfo"), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth(), onClick = {
                                send(StockAction("copyToServer", target.id, target.version)) {}
                            }) { Text(label("stockUploadPreview")) }
                        }
                        stock.transfer?.takeIf { it.id == target.id && it.kind != "copyNewStock" }?.let {
                            StockReport(it, labels, enabled, send)
                        }
                    }
                }
            }
        }
        if (stock.truncated) Text(label("stockLimit"))
        val plan = stock.transfer?.takeIf { it.kind == "copyNewStock" }
        if (plan?.completed == true) Text(label("transferDone"))
        if (stock.localItems.isNotEmpty()) {
            HorizontalDivider()
            Text(label("copyNewStock"), style = MaterialTheme.typography.titleMedium)
            val first = stock.importLocations.isEmpty()
            Text(label(if (first) "stockImportFirst" else "stockImportInfo"), style = MaterialTheme.typography.bodySmall)
            if (stock.importsTruncated) Text(label("stockImportLimit"))
            var source by remember(plan) { mutableStateOf(plan?.id) }
            var bin by remember(plan) { mutableStateOf(plan?.locationId) }
            var name by remember(plan) { mutableStateOf(plan?.locationName.orEmpty()) }
            ChoicePicker(label("stockImportSource"), stock.localItems, source, enabled) { source = it }
            if (first) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                    label = { Text(label("stockImportLocation")) })
            } else {
                ChoicePicker(label("stockImportLocation"), stock.importLocations, bin, enabled) { bin = it }
            }
            val ready = stock.localItems.any { it.id == source } &&
                (if (first) name.isNotBlank() else stock.importLocations.any { it.id == bin })
            OutlinedButton(enabled = enabled && ready, modifier = Modifier.fillMaxWidth(), onClick = {
                send(StockAction("copyNewStock", id = source, locationId = bin.takeUnless { first },
                    locationName = name.takeIf { first })) {}
            }) { Text(label("stockUploadPreview")) }
            val matches = if (first) plan?.locationName == name.trim() else plan?.locationId == bin
            if (plan != null && !plan.completed && plan.id == source && matches) {
                StockReport(plan, labels, enabled, send)
            }
        }
    }
    if (stock.drafts.isNotEmpty()) Text(label("pendingStock"), style = MaterialTheme.typography.titleMedium)
    stock.drafts.forEach { draft ->
        draft.label?.let {
            Text(it, style = MaterialTheme.typography.titleSmall)
            Text(label(if (draft.kind == "issue") "stockOut" else "stockIn") + " · " + draft.quantity)
            Text(label("stockPrevious") + " · " + draft.previous)
        }
        draft.error?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
        if (draft.paused) {
            draft.version?.let { version ->
                Button(enabled = enabled, onClick = {
                    confirm = StockAction("retry", draft.id, version, attempts = draft.attempts)
                }) { Text(label("retryStock")) }
            }
            TextButton(enabled = enabled, onClick = {
                confirm = StockAction("discard", draft.id, attempts = draft.attempts)
            }) { Text(label("discardStock")) }
        }
    }
    confirm?.let { action ->
        val key = if (action.kind == "retry") "retryStock" else "discardStock"
        AlertDialog(
            onDismissRequest = { confirm = null }, title = { Text(label(key)) },
            text = { Text(label(key + "Warning")) },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(label("cancel")) } },
            confirmButton = {
                Button(enabled = enabled, onClick = {
                    confirm = null
                    send(action) {}
                }) { Text(label(key)) }
            },
        )
    }
}

@Composable
private fun StockAvailabilityPanel(report: StockAvailabilityReport, readOnly: Set<String>, labels: JSONObject, enabled: Boolean) {
    fun label(key: String) = labels.getString(key)
    var expanded by remember { mutableStateOf(false) }
    DashboardDisclosure(labels, label("stockReport"), "chart", report.items.size.toString(), expanded,
        if (!enabled) null else ({ expanded = !expanded }))
    if (!expanded) return
    var search by remember { mutableStateOf("") }
    var depleted by remember { mutableStateOf(false) }
    val rows = remember(report, search, depleted) {
        val term = search.trim()
        report.items.filter {
            (!depleted || it.depleted) && (it.title.contains(term, ignoreCase = true) ||
                it.breakdown.contains(term, ignoreCase = true))
        }
    }
    var page by remember(rows) { mutableIntStateOf(1) }
    val pages = maxOf(1, (rows.size + 9) / 10)
    Text(label("stockVisibleScope"), style = MaterialTheme.typography.bodySmall)
    DashboardMetrics(listOf(
        DashboardMetric(label("stockVisibleItems"), "inventory", report.items.size.toString()),
        DashboardMetric(label("storagePlaces"), "location", report.locationCount.toString()),
    ))
    StockFilterBar(labels, search, depleted, label("stockDepleted") + " · " + report.depletedCount, enabled) { term, only ->
        search = term
        depleted = only
    }
    Text(
        if (rows.isEmpty()) label("emptyWorkspace") else label("connectedMatches").replace("{count}", rows.size.toString())
            .replace("{page}", page.toString()).replace("{pages}", pages.toString()),
        style = MaterialTheme.typography.labelMedium,
    )
    if (pages > 1) CatalogPager(labels, page, page < pages, enabled) { page += it }
    for (row in rows.drop((page - 1) * 10).take(10)) {
        OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(DashboardLayout.gap), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WebIcon(if (row.depleted) "warning" else "box",
                        tint = if (row.depleted) MaterialTheme.colorScheme.warningTint else MaterialTheme.colorScheme.primary)
                    Text(row.title, style = MaterialTheme.typography.titleSmall)
                }
                if (row.id in readOnly) Text(label("plantReadOnly"), style = MaterialTheme.typography.labelSmall)
                Text(row.breakdown, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun StockFilterBar(
    labels: JSONObject, search: String, selected: Boolean, title: String, enabled: Boolean = true,
    change: (String, Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val stack = width < 336.dp
        @Composable fun toggle() {
            FilterChip(selected = selected, enabled = enabled, onClick = { change(search, !selected) },
                leadingIcon = { WebIcon(if (selected) "check" else "warning") }, label = { Text(title) })
        }
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DashboardSearch(labels.getString("stockSearch"), search, labels.getString("clearFilters"),
                    reset = if (search.isEmpty() && !selected) null else ({ change("", false) }),
                    placeholder = labels.getString(if (width < 560.dp) "searchWorkspace" else "stockSearch"),
                    enabled = enabled) { change(it.take(240), selected) }
                if (!stack) toggle()
            }
            if (stack) toggle()
        }
    }
}

@Composable
internal fun ChoicePicker(
    title: String, choices: List<NamedChoice>, selected: String?, enabled: Boolean, pick: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val choice = choices.firstOrNull { it.id == selected }
    Box {
        OutlinedButton(enabled = enabled, modifier = Modifier.fillMaxWidth(), onClick = { expanded = true }) {
            Text(choice?.let { "$title · ${it.name}" } ?: title)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { row ->
                DropdownMenuItem(text = { Text(row.name) }, onClick = {
                    pick(row.id)
                    expanded = false
                })
            }
        }
    }
}

@Composable
private fun StockReport(
    plan: StockTransfer, labels: JSONObject, enabled: Boolean, send: (StockAction, () -> Unit) -> Unit,
) {
    fun label(key: String) = labels.getString(key)
    val upload = plan.kind == "copyToServer"
    val creating = plan.kind == "copyNewStock"
    if (!creating) Text(label(plan.kind), style = MaterialTheme.typography.titleSmall)
    plan.projection?.let { Text(label("balance") + " · " + it) }
    Text(label("stockTransferIncoming") + " · " + plan.incoming)
    Text(label("stockTransferDuplicates") + " · " + plan.duplicates)
    when {
        plan.completed -> Text(label("transferDone"))
        plan.conflict && creating -> Text(label("stockImportConflict"))
        plan.conflict -> Text(label(if (upload) "stockUploadBlocked" else "stockTransferBlocked"))
        plan.proof == null -> Text(label(if (upload) "stockTransferMatched" else "stockTransferCurrent"))
        else -> {
            if (plan.createItem && !creating) Text(label("stockTransferNew"))
            TransferConfirmation(labels, enabled, plan.proof) { secret ->
                send(StockAction(plan.kind, plan.id, plan.version, proof = plan.proof,
                    backupPassword = secret, locationId = plan.locationId, locationName = plan.locationName)) {}
            }
        }
    }
}

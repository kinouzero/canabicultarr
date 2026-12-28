package app.canabicultarr.prototype

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.canabicultarr.engine.*
import java.math.BigDecimal
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun StockBrowser(engine: AndroidSites, labels: JSONObject, close: () -> Unit) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var listPage by rememberSaveable { mutableIntStateOf(1) }
    var historyPage by rememberSaveable(selected) { mutableIntStateOf(1) }
    var search by rememberSaveable { mutableStateOf("") }
    var lowOnly by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var direction by rememberSaveable(selected) { mutableStateOf<String?>(null) }
    var moving by rememberSaveable(selected) { mutableStateOf<String?>(null) }
    var workspace by rememberSaveable { mutableStateOf<WorkspaceRoute?>(null) }
    val grid = rememberLazyGridState()
    val id = selected
    workspace?.let { route ->
        LocalWorkspace(engine, labels, route) {
            historyPage = 1
            workspace = null
        }
        return
    }

    val page = if (id == null) listPage else historyPage
    val term = search.trim()
    var movementCount by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    var result by remember(id, page, refresh, term, lowOnly) { mutableStateOf<RecordResult?>(null) }
    fun back() {
        if (id == null) close() else selected = null
    }
    BackHandler { back() }
    LaunchedEffect(id, page, refresh, term, lowOnly) {
        val job = currentCoroutineContext()
        suspend fun read(request: RecordRequest) = withContext(Dispatchers.IO) {
            engine.execute(request, cancelled = { !job.isActive })
        }
        if (id == null) {
            if (term.isNotEmpty()) delay(220)
            val rows = read(RecordRequest.Items(page, term, lowOnly))
            if (page > 1 && rows.error == null && rows.data.isEmpty()) listPage-- else result = rows
        } else {
            val rows = read(RecordRequest.Movements(id, page))
            val snapshot = rows.stockSnapshot
            if (snapshot != null && page > 1 && snapshot.movementCount != movementCount) {
                historyPage = 1
            } else {
                if (snapshot != null) movementCount = snapshot.movementCount
                result = rows
            }
        }
    }

    fun label(key: String) = labels.getString(key)
    val rows = result
    val stock = rows?.stockSnapshot?.item
    val colors = MaterialTheme.colorScheme
    fun openEditor(target: StockItem, kind: String) {
        moving = target.id
        direction = kind
    }
    fun filter(value: String, low: Boolean) {
        search = value.take(240)
        lowOnly = low
        listPage = 1
        grid.requestScrollToItem(0)
    }
    Column(
        Modifier.safeDrawingPadding().fillMaxWidth().wrapContentWidth().widthIn(max = DashboardLayout.maxWidth)
            .fillMaxSize().padding(DashboardLayout.gap),
        verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            DashboardIconButton("chevronLeft", label("back"), onClick = ::back)
            Text(label("inventory"), Modifier.weight(1f).padding(horizontal = 8.dp),
                style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            DashboardIconButton("refresh", label("refresh"), rows != null) { refresh++ }
            if (id == null) {
                DashboardIconButton("plus", label("createItem")) { direction = "create" }
            } else {
                DashboardIconButton("edit", label("edit"), stock != null) { workspace = WorkspaceRoute("item", id) }
            }
        }
        if (id == null) {
            StockFilterBar(labels, search, lowOnly, label("lowStock"), change = ::filter)
        }
        val empty = when {
            id != null -> "emptyMovements"
            lowOnly || term.isNotEmpty() -> "catalogNoMatches"
            else -> "emptyStock"
        }
        when {
            rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            rows.error != null -> Text(labels.optString(rows.error, label("storageUnavailable")), color = colors.error)
            id != null && stock == null -> Text(label("stockUnavailable"), color = colors.error)
            id == null && rows.data.isEmpty() -> OutlinedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    WebIcon("inventory", tint = colors.primary)
                    Text(label(empty))
                }
            }
            id == null -> LazyVerticalGrid(
                dashboardCells(), state = grid, modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.gap),
            ) {
                items(rows.data.filterIsInstance<StockItem>(), key = { it.id }) { row ->
                    StockCard(row, labels, open = { selected = row.id },
                        edit = { workspace = WorkspaceRoute("item", row.id) },
                        move = { openEditor(row, it) })
                }
            }
            stock != null -> key(page, refresh) {
                val date = rememberLocaleFormat { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, it) }
                val format = rememberStockFormat(stock, labels)
                LazyColumn(Modifier.weight(1f).widthIn(max = 720.dp).align(Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        StockCard(stock, labels, places = { workspace = WorkspaceRoute("stockPlaces", id) },
                            move = { openEditor(stock, it) })
                    }
                    item { Text(label("serverStockMovements"), style = MaterialTheme.typography.titleMedium) }
                    if (rows.data.isEmpty()) item { Text(label(empty), color = colors.onSurfaceVariant) }
                    items(rows.data.filterIsInstance<Movement>(), key = { it.id }) { movement ->
                        val receipt = movement.delta > 0
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WebIcon("arrowUp", Modifier.rotate(if (receipt) 180f else 0f),
                                tint = if (receipt) colors.primary else colors.onSurfaceVariant)
                            Column(Modifier.weight(1f)) {
                                Text(label(if (receipt) "stockIn" else "stockOut"), style = MaterialTheme.typography.labelLarge)
                                Text(date.format(Date(movement.createdAt)), color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Text((if (receipt) "+" else "") + format(movement.delta), style = MaterialTheme.typography.titleMedium,
                                color = if (receipt) colors.primary else colors.onSurface)
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
        if (page > 1 || rows?.hasNext == true) {
            fun turn(delta: Int) {
                if (id == null) {
                    grid.requestScrollToItem(0)
                    listPage += delta
                } else historyPage += delta
            }
            CatalogPager(labels, page, rows?.hasNext == true, rows != null, ::turn)
        }
    }
    direction?.let { kind ->
        val target = if (kind == "create") null else stock ?: rows?.data?.firstOrNull { it.id == moving } as? StockItem
        if (kind == "create" || target != null) {
            StockEditor(target, kind, engine, labels, dismiss = { direction = null }) { row ->
                direction = null
                if (kind == "create") selected = row.id
                historyPage = 1
                refresh++
            }
        }
    }
}

private fun StockItem.displayUnit(labels: JSONObject, value: Long? = null): String {
    if (unit != "piece") return unit
    return labels.getString(if (value == null || value == 1L || value == -1L) "stockPiece" else "serverUnitPiece")
        .lowercase()
}

@Composable
private fun rememberStockFormat(stock: StockItem, labels: JSONObject): (Long) -> String {
    val number = rememberLocaleFormat { NumberFormat.getNumberInstance(it).apply { maximumFractionDigits = 6 } }
    return { value -> number.format(BigDecimal.valueOf(value, stock.decimals.toInt())) + " " + stock.displayUnit(labels, value) }
}

@Composable
private fun StockCard(
    stock: StockItem, labels: JSONObject, open: (() -> Unit)? = null, edit: (() -> Unit)? = null,
    places: (() -> Unit)? = null, move: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val format = rememberStockFormat(stock, labels)
    val kind = stock.kind ?: "stockGeneral"
    val icon = when (kind) {
        "stockSeed" -> "seed"
        "stockPot" -> "pot"
        "stockFertilizer" -> "ph"
        "stockSoil" -> "substrate"
        else -> "box"
    }
    val minimum = stock.minimum
    val low = minimum != null && stock.balance <= minimum
    val tint = if (low) colors.warningTint else colors.primary
    OutlinedCard(
        modifier = if (open == null) Modifier else Modifier.clip(MaterialTheme.shapes.large).clickable(onClick = open),
        colors = CardDefaults.outlinedCardColors(containerColor = colors.surfaceContainerLow),
        border = BorderStroke(1.dp, if (low) tint.copy(alpha = .55f) else colors.outlineVariant),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth().padding(DashboardLayout.gap), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WebIcon(icon, tint = colors.primary)
                Text(labels.getString(kind), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = colors.primary)
                if (low) WebIcon("warning", tint = tint)
                Text(labels.getString(if (low) "lowStock" else if (stock.balance == 0L) "stockDepleted" else "balance"),
                    style = MaterialTheme.typography.labelMedium, color = tint)
            }
            if (open != null) DashboardRecordName(stock.name, stock.id)
            else Text(stock.name, style = MaterialTheme.typography.titleLarge)
            stock.place?.let { place ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WebIcon("location", size = 16.dp, tint = colors.onSurfaceVariant)
                    Text(labels.getString("stockPreferred") + " · " + place,
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            Column(Modifier.fillMaxWidth().background(tint.copy(alpha = .07f), MaterialTheme.shapes.medium)
                .padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.End) {
                Text(format(stock.balance), style = MaterialTheme.typography.titleLarge, color = tint)
                if (minimum != null) Text(labels.getString("stockMinimum") + " · " + format(minimum),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            FlowRow(Modifier.fillMaxWidth()) {
                for (kind in listOf("receipt", "issue")) {
                    val receipt = kind == "receipt"
                    TextButton(onClick = { move(kind) }, enabled = receipt || stock.balance > 0) {
                        WebIcon("arrowUp", Modifier.rotate(if (receipt) 180f else 0f), size = 16.dp)
                        Spacer(Modifier.width(4.dp))
                        Text(labels.getString(if (receipt) "stockIn" else "stockOut"))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (edit != null) DashboardIconButton("edit", labels.getString("edit"), onClick = edit)
                if (places != null) DashboardIconButton("location", labels.getString("stockByLocation"), onClick = places)
            }
        }
    }
}

@Composable
private fun StockEditor(
    item: StockItem?, kind: String, engine: AndroidSites, labels: JSONObject,
    dismiss: () -> Unit, saved: (LocalRecord) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var input by rememberSaveable { mutableStateOf("") }
    var unit by rememberSaveable { mutableStateOf("piece") }
    var decimals by rememberSaveable { mutableIntStateOf(0) }
    val title = if (item == null) "createItem" else if (kind == "issue") "stockOut" else "stockIn"
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(labels.getString(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item == null) {
                    OutlinedTextField(modifier = Modifier.fillMaxWidth(), value = input, onValueChange = { input = it; error = null }, enabled = !busy, singleLine = true,
                        label = { Text(labels.getString("itemName")) })
                    val units = listOf("piece", "g", "kg", "ml", "l", "m").map {
                        StockChoice(it, if (it == "piece") labels.getString("stockPiece") else it)
                    }
                    ChoicePicker(labels.getString("unit"), units, unit, !busy) {
                        unit = it
                        decimals = if (it == "piece") 0 else 3
                    }
                    if (unit != "piece") {
                        val options = (0..3).map { StockChoice(it.toString(), it.toString()) }
                        ChoicePicker(labels.getString("decimalPlaces"), options, decimals.toString(), !busy) {
                            decimals = it.toInt()
                        }
                    }
                } else {
                    Text(item.name)
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(), value = input, singleLine = true, enabled = !busy, isError = error != null,
                        onValueChange = { input = it; error = null },
                        label = { Text(labels.getString("quantity") + " · " + item.displayUnit(labels)) },
                        keyboardOptions = KeyboardOptions(keyboardType = if (item.decimals == 0L) KeyboardType.Number else KeyboardType.Decimal),
                    )
                }
                error?.let { Text(labels.optString(it, labels.getString("storageUnavailable")), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(enabled = !busy && input.isNotBlank(), onClick = {
                if (busy) return@Button
                busy = true
                val request = if (item == null) RecordRequest.CreateItem(input, unit, decimals)
                    else RecordRequest.RecordMovement(item.id, kind, input)
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        engine.execute(request, cancelled = { !isActive })
                    }
                    busy = false
                    if (result.status == 201) saved(result.data.single()) else error = result.error ?: "storageUnavailable"
                }
            }) { Text(labels.getString(if (item == null) "createItem" else "moveStock")) }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text(labels.getString("cancel")) } },
    )
}

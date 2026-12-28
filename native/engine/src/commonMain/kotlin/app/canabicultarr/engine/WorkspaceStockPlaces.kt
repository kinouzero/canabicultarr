package app.canabicultarr.engine

internal fun WorkspaceController.stockPlaces(): Panel {
    val itemId = id.substringBefore(':')
    val item = records.item(itemId, ::StockItem).executeAsOneOrNull() ?: missing()
    val stock = StockPlaces(db, itemId, item.balance)
    val places = db.stockPlacesQueries
    val title = item.choice().name
    fun amount(units: Long) = units.formattedStock(item.decimals.toInt()) + " " + item.unit
    fun units(values: Map<String, String>) = values.getValue("quantity").stockUnits(item.decimals.toInt(), wholeDigits = 19)
    fun place(key: String) = key.takeUnless { it == UNASSIGNED_STOCK }

    when (request.screen) {
        "stockPlaces" -> {
            val rows = places.places(itemId, term, limit, offset).executeAsList().map {
                Row(name = it.name, detail = amount(it.units), screen = "stockAt", id = "$itemId:" + it.id,
                    badge = if (it.id == stock.preferred) "stockPreferred" else "")
            }
            val links = buildList {
                add(link("newPlace", "newPlace"))
                if (item.balance > 0 && places.places(itemId, "", 1, 0).executeAsOneOrNull() != null) {
                    add(link("transferStock", "stockMove", itemId))
                }
                add(link("stockTransfers", "stockTransfers", itemId))
                add(link("serverStockMovements", "stockMovements", itemId))
                if (term.isEmpty() && offset == 0L) {
                    add(Row(label = "stockUnassigned", detail = amount(stock.available(null)),
                        screen = "stockAt", id = "$itemId:$UNASSIGNED_STOCK"))
                }
            }
            return paged("stockByLocation", title, rows, links)
        }
        "stockTransfers" -> {
            val rows = places.history(itemId, limit, offset).executeAsList().map {
                val label = when {
                    it.source == null -> "stockAssignTo"
                    it.target == null -> "stockRemoveFrom"
                    else -> ""
                }
                Row(label = label, name = listOfNotNull(it.source, it.target).joinToString(" → "),
                    detail = amount(it.units), at = it.created_at)
            }
            return paged("stockTransfers", title, rows, search = false)
        }
    }

    val selected = id.substringAfter(':', "")
    val options = buildList {
        add(Option(UNASSIGNED_STOCK, "stockUnassigned"))
        for (row in places.places(itemId, "", 100, 0).executeAsList()) {
            add(Option(row.id, name = row.name + " · " + amount(row.units)))
        }
        for (key in listOfNotNull(selected.takeIf { it.isNotEmpty() }, stock.preferred)) {
            if (none { it.value == key }) {
                val preset = q.preset(key, "places").executeAsOneOrNull() ?: missing()
                add(Option(key, name = preset.name + " · " + amount(stock.available(key))))
            }
        }
    }
    val quantity = Field("quantity", "quantity", "number", required = true)
    if (request.screen == "stockAt") {
        val location = selected.ifEmpty { stock.preferred ?: UNASSIGNED_STOCK }
        val fields = listOf(
            choice("location", "stockLocation", options, location, true),
            choice("kind", "stockDirection", listOf(Option("receipt", "stockIn"), Option("issue", "stockOut")), "receipt", true),
            quantity,
        )
        val links = buildList {
            if (item.balance > 0 && options.size > 1) add(link("transferStock", "stockMove", id))
            add(stockCountLink(item, location, stock.available(place(location))))
        }
        return form("stockAt", fields, title, links, "moveStock") { values ->
            val delta = if (values.getValue("kind") == "issue") -units(values) else units(values)
            store.move(itemId, item.balance, delta, selected = values.getValue("location"))
        }
    }

    val unassigned = stock.available(null)
    val origin = when {
        selected.isNotEmpty() && stock.available(place(selected)) > 0 -> selected
        stock.preferred != null && stock.available(stock.preferred) > 0 -> stock.preferred
        unassigned > 0 -> UNASSIGNED_STOCK
        else -> options.getOrNull(1)?.value
    }
    val fields = listOf(
        choice("source", "stockSourcePlace", options, origin, true),
        choice("target", "stockTargetPlace", options, selected.takeIf { it != origin }, true),
        quantity,
    )
    return form("transferStock", fields, title,
        listOf(Row(label = "stockUnassigned", detail = amount(unassigned))), "transferStock") { values ->
        stock.transfer(place(values.getValue("source")), place(values.getValue("target")), units(values), now)
    }
}

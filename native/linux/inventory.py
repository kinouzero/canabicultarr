"""Presentation shared by the standalone catalog and the authorized workspace rows."""

from decimal import Decimal

from gi.repository import Gtk

from cards import card_time, caption, icon, short_label
from display_locale import display_date, display_number


ITEM_ICONS = {
    "stockSeed": "seed", "stockFertilizer": "ph", "stockSoil": "substrate", "stockPot": "pot",
    "stockGeneral": "box", "serverTypeSeeds": "seed", "serverTypeFertilizer": "ph",
    "serverTypeSubstrate": "substrate", "serverTypeContainer": "pot", "serverTypeOther": "box",
}
MOVEMENTS = {
    "stockIn": ("plus", "+"), "stockOut": ("arrowUp", "-"),
    "serverReceiveStock": ("plus", "+"), "serverIssueStock": ("arrowUp", "-"),
    "serverTransferStock": ("arrow", ""), "serverCountStock": ("check", ""),
}
HISTORIES = {"stockMovements", "guestStockMovements", "serverStockMovements"}


def display_amount(labels, raw):
    value, _, unit = raw.partition(" ")
    if unit == "piece":
        unit = labels["stockPiece" if value == "1" else "serverUnitPiece"]
    unit = {"l": "L", "ml": "mL"}.get(unit, unit)
    return f"{display_number(value)} {unit}".rstrip()


def amount(labels, item, units):
    value = Decimal(units).scaleb(-item["decimals"])
    return display_amount(labels, f'{value:f} {item["unit"]}')


def item_status(item):
    minimum = item.get("minimum")
    if minimum is not None and item["balance"] <= minimum:
        return "lowStock"
    return "stockDepleted" if not item["balance"] else None


def item_identity(labels, kind, status=None):
    line = Gtk.Box(spacing=6)
    line.append(icon(ITEM_ICONS.get(kind, "box")))
    line.append(Gtk.Label(label=labels.get(kind, labels["stockGeneral"]), css_classes=["caption", "accent"]))
    if status:
        warning = status in ("lowStock", "serverLowStock")
        badge = Gtk.Box(spacing=4, css_classes=["stock-badge"])
        if warning:
            badge.append(icon("warning", 14))
        badge.append(Gtk.Label(label=labels.get(status, status), css_classes=["caption"]))
        line.append(badge)
    return line


def item_facts(labels, item):
    facts = Gtk.Box(spacing=12)
    if place := item.get("place"):
        facts.append(caption("location", place))
    if item.get("minimum") is not None:
        value = amount(labels, item, item["minimum"])
        facts.append(caption("filters", f'{labels["stockMinimum"]} · {value}'))
    facts.set_visible(facts.get_first_child() is not None)
    return facts


def stock_button(symbol, label, action, *, compact=False):
    content = Gtk.Box(spacing=6, halign=Gtk.Align.CENTER)
    content.append(icon(symbol))
    if not compact:
        content.append(Gtk.Label(label=label))
    button = Gtk.Button(child=content, tooltip_text=label, valign=Gtk.Align.CENTER)
    button.update_property([Gtk.AccessibleProperty.LABEL], [label])
    button.connect("clicked", lambda _: action())
    return button


def stock_line():
    return Gtk.Box(spacing=12, margin_start=12, margin_end=12, margin_top=12, margin_bottom=12)


def quantity_label(value, warning=False):
    label = Gtk.Label(label=value, xalign=1, selectable=True, valign=Gtk.Align.CENTER, width_chars=14,
                      css_classes=["stock-quantity"])
    if warning:
        label.add_css_class("warning")
    return label


def local_item(owner, item):
    labels = owner.labels
    status = item_status(item)
    line = stock_line()
    body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, hexpand=True)
    body.append(item_identity(labels, item.get("kind"), status))
    body.append(short_label(item["name"], "heading"))
    body.append(item_facts(labels, item))
    line.append(body)
    for symbol, title, screen in (("inventory", "moveStock", "stockAt"), ("edit", "serverEditItem", "item")):
        line.append(stock_button(symbol, f'{labels[title]} · {item["name"]}',
                                 lambda target=screen: owner.open_stock_workspace(target, item["id"]), compact=True))
    line.append(quantity_label(amount(labels, item, item["balance"]), status == "lowStock"))
    return line


def ledger_entry(labels, record):
    key = record["label"]
    symbol, sign = MOVEMENTS[key]
    line = stock_line()
    line.append(icon(symbol, 20))
    body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5, hexpand=True)
    body.append(short_label(labels[key], "heading"))
    if stamp := card_time(record["at"]):
        body.append(caption("clock", display_date(stamp, "%x %H:%M")))
    detail, quantity = record["detail"], record["name"]
    if key in ("stockIn", "stockOut"):
        quantity = display_amount(labels, quantity)
        detail = " → ".join(display_amount(labels, n) for n in detail.split(" → "))
    if detail:
        body.append(short_label(detail, "caption"))
    line.append(body)
    line.append(quantity_label(sign + quantity))
    return line


def workspace_stock_row(labels, screen, record):
    """Style only the fields supplied by the workspace, never infer actions or totals."""
    if screen in HISTORIES and record["label"] in MOVEMENTS:
        return ledger_entry(labels, record)
    if (screen in ("stock", "stockLow", "serverItems", "serverLowStock")
            and record["screen"] in ("item", "serverItem")):
        remote = record["screen"] == "serverItem"
        kind = record["label"] or record["badge"]
        status = record["badge"] if remote else "lowStock" if record["warning"] else ""
        if remote:
            # The server appends the visible balance after an optional SKU.
            note, _, quantity = record["detail"].rpartition(" · ")
        else:
            quantity, _, note = record["detail"].partition(" · ")
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, hexpand=True)
        body.append(item_identity(labels, kind, status))
        body.append(short_label(record["name"], "heading"))
        if note:
            body.append(caption("hash" if remote else "location", note))
        line = stock_line()
        line.append(body)
        line.append(quantity_label(quantity, record["warning"]))
        return line
    if screen == "serverItem" and record["label"] == "serverItemType" and record["badge"] in ITEM_ICONS:
        line = stock_line()
        line.append(item_identity(labels, record["badge"]))
        return line
    if screen == "serverItem" and record["label"] in ("serverStockQuantity", "serverStockThreshold",
                                                        "serverStockCapacity", "serverStockDose"):
        line = stock_line()
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True)
        body.append(short_label(labels[record["label"]], "heading"))
        if status := record["badge"]:
            body.append(caption("warning" if record["warning"] else "info", labels.get(status, status)))
        line.append(body)
        line.append(quantity_label(record["detail"], record["warning"]))
        return line
    if screen in ("stockPlaces", "guestStockPlaces", "serverStockBalances") and record["detail"]:
        line = stock_line()
        line.append(icon("location"))
        line.append(short_label(record["name"] or labels.get(record["label"], ""), "heading"))
        if record["badge"]:
            line.append(Gtk.Label(label=labels.get(record["badge"], record["badge"]), css_classes=["caption"]))
        line.append(quantity_label(record["detail"]))
        return line
    return None


class InventoryBar(Gtk.Box):
    def __init__(self, owner):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=12, visible=False)
        self.owner = owner
        self.last = None
        labels = owner.labels
        self.catalog = Gtk.Box(spacing=12)
        self.append(self.catalog)
        self.search = Gtk.SearchEntry(placeholder_text=labels["stockSearch"], hexpand=True)
        self.search.get_delegate().set_max_length(240)
        self.search.update_property([Gtk.AccessibleProperty.LABEL], [labels["stockSearch"]])
        self.search.connect("search-changed", self.reload)
        self.search.connect("activate", self.reload)
        self.catalog.append(self.search)
        self.low = Gtk.ToggleButton(label=labels["lowStock"])
        self.low.connect("toggled", self.reload)
        self.catalog.append(self.low)
        self.shortcuts = Gtk.Box(spacing=12)
        self.catalog.append(self.shortcuts)
        for symbol, title, screen in (("location", "storagePlaces", "places"), ("seed", "stockStrains", "stockStrains"),
                                      ("chart", "stockReport", "stockPeriods")):
            self.shortcuts.append(stock_button(symbol, labels[title],
                                               lambda target=screen: owner.open_stock_workspace(target)))
        self.summary = Gtk.Box(spacing=12)
        self.append(self.summary)

    def criteria(self):
        return dict(search=self.search.get_text().strip(), lowOnly=self.low.get_active())

    def request(self, page):
        self.last = self.criteria()
        return dict(operation="listItems", page=page, **self.last)

    def reload(self, *_):
        if (not self.owner.pending and not self.owner.closed and self.owner.site_page is not None
                and self.owner.stock_item is None and self.last != self.criteria()):
            self.owner.run(1)

    def show_item(self, item):
        self.catalog.set_visible(item is None)
        self.summary.set_visible(item is not None)
        while child := self.summary.get_first_child():
            self.summary.remove(child)
        if not item:
            return
        labels = self.owner.labels
        self.summary.append(item_identity(labels, item.get("kind"), item_status(item)))
        facts = item_facts(labels, item)
        facts.set_hexpand(True)
        self.summary.append(facts)
        for symbol, title, screen in (("location", "stockAt", "stockAt"), ("edit", "serverEditItem", "item")):
            self.summary.append(stock_button(symbol, labels[title],
                                            lambda target=screen: self.owner.open_stock_workspace(target, item["id"])))

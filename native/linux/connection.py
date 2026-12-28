"""Server connection shown separately from the offline journal."""

import base64
import platform
from bisect import bisect_right
from datetime import date, datetime
from pathlib import Path

import gi

gi.require_version("Gtk", "4.0")
from gi.repository import Gio, GLib, Gtk, Pango

from account import Account, Keyring, read_qr
from agenda_grid import AgendaGrid
from display_locale import display_date


TRANSFER_LIMIT = 2_097_152


def read_attachment(path):
    if not path or not path.is_file():
        return None
    with path.open("rb") as source:
        data = source.read(TRANSFER_LIMIT + 1)
    return data if 0 < len(data) <= TRANSFER_LIMIT else None


def column():
    return Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)


def text(value=""):
    return Gtk.Label(label=value, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, xalign=0)


def selected_row(picker, rows):
    # Some GTK versions keep the first item selected when given INVALID_LIST_POSITION.
    position = picker.get_selected()
    return rows[position - 1] if 1 <= position <= len(rows) else None


def timestamp(milliseconds):
    return display_date(datetime.fromtimestamp(milliseconds / 1000), "%x %X")


def save_copy(window, message, copy):
    chooser = Gtk.FileChooserNative.new(window.labels["export"], window, Gtk.FileChooserAction.SAVE,
                                        window.labels["save"], window.labels["cancel"])
    chooser.set_current_name(copy["name"])

    def saved(file, result):
        try:
            file.replace_contents_finish(result)
            key = "copySaved"
        except GLib.Error:
            key = "storageUnavailable"
        message.set_text(window.labels[key])

    def selected(dialog, response):
        if response == Gtk.ResponseType.ACCEPT:
            flags = Gio.FileCreateFlags.PRIVATE | Gio.FileCreateFlags.REPLACE_DESTINATION
            data = GLib.Bytes.new(base64.b64decode(copy["content"], validate=True))
            dialog.get_file().replace_contents_bytes_async(data, None, False, flags, None, saved)
        dialog.destroy()
        window.chooser = None

    window.chooser = chooser
    chooser.connect("response", selected)
    chooser.show()


class ConnectedCalendar(Gtk.Box):
    """Filter the authorized catalog by stage deadlines, independently of watering."""

    def __init__(self, labels, refresh):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=6)
        self.labels, self.refresh = labels, refresh
        self.day = None
        self.toggle = Gtk.ToggleButton(label=labels["connectedCalendar"])
        self.toggle.connect("clicked", self.clear_filter)
        self.append(self.toggle)
        self.hint = text(labels["connectedCalendarHint"])
        self.hint.add_css_class("caption")
        self.append(self.hint)
        self.grid = AgendaGrid(self, self.change_mode)
        self.append(self.grid)

    def reset(self):
        self.day = None
        self.toggle.set_active(False)
        self.grid.anchor = date.today()
        self.grid.mode.set_selected(0)

    def clear_filter(self, *_):
        self.day = None
        self.refresh()

    def choose_day(self, day):
        if day not in self.grid.days:
            self.grid.anchor = day
        self.day = day
        self.refresh()

    def change_mode(self):
        if self.day is not None:
            self.grid.anchor = self.day
        self.refresh()

    def filter_rows(self, rows, current):
        available = current != "connectedWatering"
        self.set_visible(available)
        if not available:
            self.toggle.set_active(False)
            self.day = None
        active = self.toggle.get_active()
        self.hint.set_visible(active)
        self.grid.set_visible(active)
        if not active:
            return rows
        starts = self.grid.boundaries()
        counts = [0] * len(self.grid.days)
        matching = []
        for row in rows:
            deadline = row.get("stageDueAt")
            if deadline is None or not row.get("scheduleGroup"):
                continue
            index = bisect_right(starts, deadline) - 1
            if 0 <= index < len(counts):
                counts[index] += 1
                if self.day is None or self.day == self.grid.days[index]:
                    matching.append(row)
        self.grid.render(counts, "connectedDayCount")
        return matching


class ConnectedPicker(Gtk.Box):
    """Page the current authorized snapshot without changing the selected target."""

    page_size = 20
    quick_filters = ()

    def __init__(self, labels, entries, selected, on_change):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.labels, self.entries, self.on_change = labels, entries, on_change
        self.current = next((entry for entry in entries if entry["id"] == selected), None)
        self.header = Gtk.Box(spacing=8, visible=self.optional or self.current is not None)
        self.change = Gtk.Button(label=labels[self.button_key], hexpand=True)
        self.change.connect("clicked", lambda _: self.toggle(not self.browser.get_visible()))
        self.header.append(self.change)
        if self.optional:
            self.clear = Gtk.Button(icon_name="edit-clear-symbolic", tooltip_text=labels["cancelSelection"],
                                    visible=self.current is not None)
            self.clear.update_property([Gtk.AccessibleProperty.LABEL], [labels["cancelSelection"]])
            self.clear.connect("clicked", lambda _: self.choose(None))
            self.header.append(self.clear)
        self.append(self.header)
        self.browser = column()
        self.append(self.browser)
        self.search = Gtk.Entry(placeholder_text=labels[self.search_key], max_length=240)
        self.search.update_property([Gtk.AccessibleProperty.LABEL], [labels[self.search_key]])
        self.browser.append(self.search)
        self.shortcuts = {}
        self.calendar = None
        if self.quick_filters:
            self.deadlines = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
            self.browser.append(self.deadlines)
            self.deadlines.append(text(labels["connectedDeadlines"]))
            grid = Gtk.Grid(column_homogeneous=True, column_spacing=8, row_spacing=8)
            for index, key in enumerate(self.quick_filters):
                button = Gtk.ToggleButton()
                button.connect("clicked", self.toggle_filter, self.filters.index(key))
                grid.attach(button, index % 2, index // 2, 1, 1)
                self.shortcuts[key] = button
            self.deadlines.append(grid)
            self.watering_hint = text(labels["connectedWateringHint"])
            self.watering_hint.add_css_class("caption")
            self.watering_hint.set_visible(any(row.get("wateringDue") for row in entries))
            self.deadlines.append(self.watering_hint)
            self.has_dates = any(row.get("stageDueAt") is not None and row.get("scheduleGroup") for row in entries)
            if self.has_dates:
                self.calendar = ConnectedCalendar(labels, self.filter_rows)
                self.browser.append(self.calendar)
        controls = Gtk.Box(spacing=8)
        self.category = Gtk.DropDown(hexpand=True)
        self.sort = Gtk.DropDown.new_from_strings([labels["sortName"], labels[self.sort_key]])
        for picker, title in ((self.category, self.filter_label), (self.sort, self.sort_label)):
            picker.update_property([Gtk.AccessibleProperty.LABEL], [labels[title]])
            controls.append(picker)
        self.browser.append(controls)
        self.reset = Gtk.Button(label=labels["clearFilters"], halign=Gtk.Align.END)
        self.reset.connect("clicked", self.clear_filters)
        self.browser.append(self.reset)
        self.summary = text()
        self.browser.append(self.summary)
        self.results = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE)
        self.results.add_css_class("boxed-list")
        self.results.connect("row-activated", self.select)
        self.scroll = Gtk.ScrolledWindow(child=self.results, propagate_natural_height=True,
                                        max_content_height=300, hscrollbar_policy=Gtk.PolicyType.NEVER)
        self.browser.append(self.scroll)
        self.navigation = Gtk.Box(spacing=8, homogeneous=True)
        self.previous = Gtk.Button(label=labels["previous"])
        self.next = Gtk.Button(label=labels["next"])
        self.previous.connect("clicked", lambda _: self.show_page(self.page - 1))
        self.next.connect("clicked", lambda _: self.show_page(self.page + 1))
        self.navigation.append(self.previous)
        self.navigation.append(self.next)
        self.browser.append(self.navigation)
        self.search.connect("changed", self.filter_rows)
        self.filter_rows()
        self.category.connect("notify::selected", self.filter_rows)
        self.sort.connect("notify::selected", self.filter_rows)
        self.browser.set_visible(not self.optional and self.current is None)

    def toggle(self, browsing):
        self.change.set_label(self.labels["cancel" if browsing else self.button_key])
        self.browser.set_visible(browsing)
        (self.search if browsing else self.change).grab_focus()

    def select(self, _, row):
        self.choose(row.entry)

    def choose(self, entry):
        if entry is not self.current:
            self.current = entry
            self.on_change()
        self.header.set_visible(True)
        if self.optional:
            self.clear.set_visible(entry is not None)
        self.toggle(False)

    def clear_filters(self, _):
        self.updating = True
        if self.calendar:
            self.calendar.reset()
        self.category.set_selected(0)
        self.sort.set_selected(0)
        self.search.set_text("")
        self.updating = False
        self.filter_rows()

    def toggle_filter(self, _, index):
        self.category.set_selected(0 if self.category.get_selected() == index else index)

    def filter_rows(self, source=None, *_):
        if getattr(self, "updating", False):
            return
        query = self.search.get_text().strip().removeprefix("#").strip().casefold()
        groups = {key: [] for key in self.filters}
        for entry in self.entries:
            if query and not self.matches(entry, query):
                continue
            groups["filterAll"].append(entry)
            for key in self.groups(entry):
                if key in groups:
                    groups[key].append(entry)
        selected = self.category.get_selected()
        if selected >= len(self.filters):
            selected = 0
        options = [f"{self.labels[self.all_label if key == 'filterAll' else key]} ({len(group)})"
                   for key, group in groups.items()]
        if options != getattr(self, "options", None):
            self.options = options
            self.updating = True
            self.category.set_model(Gtk.StringList.new(options))
            self.category.set_selected(selected)
            self.updating = False
        current = self.filters[selected]
        for key, button in self.shortcuts.items():
            button.set_label(options[self.filters.index(key)])
            button.set_active(key == current)
        if source is self.category and current in self.quick_filters and current != "connectedWatering":
            self.updating = True
            self.sort.set_selected(1)
            self.updating = False
        rows = groups[current]
        if self.calendar and self.has_dates:
            rows = self.calendar.filter_rows(rows, current)
        by_value = self.sort.get_selected() == 1
        self.rows = sorted(rows, key=lambda row: self.order(row, by_value))
        self.show_page(1)

    def matches(self, entry, query):
        return (query in entry[self.name_key].casefold() or query in entry["id"].casefold()
                or any(fact["label"] in self.search_fields and query in (fact.get("value") or "").casefold()
                       for fact in entry.get("facts", ())))

    def show_page(self, number):
        count = len(self.rows)
        pages = max(1, (count + self.page_size - 1) // self.page_size)
        self.page = max(1, min(number, pages))
        self.previous.set_sensitive(self.page > 1)
        self.next.set_sensitive(self.page < pages)
        self.navigation.set_visible(pages > 1)
        self.scroll.set_visible(count > 0)
        self.summary.set_text(self.labels["connectedMatches"].format(count=count, page=self.page, pages=pages)
                              if count else self.labels[self.no_matches])
        while row := self.results.get_first_child():
            self.results.remove(row)
        start = (self.page - 1) * self.page_size
        for entry in self.rows[start:start + self.page_size]:
            content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, margin_start=10, margin_end=10,
                              margin_top=8, margin_bottom=8)
            self.describe(content, entry)
            row = Gtk.ListBoxRow(child=content)
            row.entry = entry
            self.results.append(row)
        self.scroll.get_vadjustment().set_value(0)


def fact_text(labels, fact):
    parts = [fact["value"]] if fact.get("value") else []
    if fact.get("time") is not None:
        parts.append(timestamp(fact["time"]))
    parts.extend(labels[key] for key in fact.get("terms", []))
    return " · ".join(parts)


def plant_status(labels, plant):
    if plant.get("wateringDue"):
        hint = next((fact_text(labels, fact) for fact in plant.get("facts", ())
                     if fact["label"] == "plannedWatering"), None)
        value = " · ".join(filter(None, (labels["connectedWatering"], hint)))
        yield dict(label="connectedDeadlines", value=value)
    access = [labels[key] for key in plant.get("accessLabels", ())]
    if access:
        yield dict(label="plantAllowedActions", value=" · ".join(access))
    if plant.get("pendingCount"):
        summary = str(plant["pendingCount"])
        if plant.get("pausedCount"):
            summary += f' ({labels["pendingPaused"]} · {plant["pausedCount"]})'
        yield dict(label="pending", value=summary)


def directory_reference(entry):
    return next((fact["value"] for fact in entry["facts"] if fact["label"] == "catalogReference"),
                "#" + entry["id"][:8])


class ConnectedPlantPicker(ConnectedPicker):
    filters = ("filterAll", "filterActive", "planned", "maturation", "filterStageDue")
    optional = False
    all_label = "filterAll"
    button_key, search_key, sort_key = "changePlant", "searchPlants", "stageDue"
    filter_label, sort_label, no_matches = "filterPlants", "sortPlants", "noMatches"
    name_key, search_fields = "label", ("strain", "plantLocation")

    def __init__(self, labels, entries, selected, on_change):
        if any(plant.get("scheduleGroup") or plant.get("wateringDue") for plant in entries):
            self.quick_filters = ("filterStageDue", "connectedWeek", "connectedLater", "connectedWatering")
            self.filters = (*self.filters, *self.quick_filters[1:])
        super().__init__(labels, entries, selected, on_change)
        self.catalog = entries
        self.scope = Gtk.Box(spacing=8, visible=False)
        self.caption = text()
        self.caption.set_hexpand(True)
        self.caption.add_css_class("heading")
        self.scope.append(self.caption)
        self.all_plants = Gtk.Button(label=labels["catalogAllPlants"], valign=Gtk.Align.CENTER)
        self.all_plants.connect("clicked", self.clear_filters)
        self.scope.append(self.all_plants)
        self.browser.prepend(self.scope)

    def show_linked(self, title, entry, matches):
        self.caption.set_text(" · ".join((self.labels[title], entry["name"], directory_reference(entry))))
        self.scope.set_visible(True)
        self.set_entries(matches)
        self.toggle(True)

    def clear_filters(self, _):
        self.scope.set_visible(False)
        self.set_entries(self.catalog)

    def set_entries(self, entries):
        self.entries = entries
        if self.shortcuts:
            self.has_dates = any(row.get("scheduleGroup") and row.get("stageDueAt") is not None for row in entries)
            water = any(row.get("wateringDue") for row in entries)
            self.deadlines.set_visible(self.has_dates or water)
            self.watering_hint.set_visible(water)
            if self.calendar:
                self.calendar.set_visible(self.has_dates)
        super().clear_filters(None)

    def groups(self, plant):
        category = plant.get("category")
        yield "filterActive" if category == "active" else category
        yield plant.get("scheduleGroup")
        if plant.get("wateringDue"):
            yield "connectedWatering"

    def order(self, plant, by_date):
        due = plant.get("stageDueAt") if by_date else None
        return due is None, due, plant["label"].casefold(), plant["id"]

    def describe(self, content, plant):
        facts = {fact["label"]: fact.get("value") for fact in plant.get("facts", ())}
        name = facts.get("photoTarget") or plant["label"]
        content.append(text(name))
        context = [facts.get("strain"), facts.get("plantLocation")]
        if any(context):
            secondary = text(" · ".join(filter(None, context)))
            secondary.add_css_class("caption")
            content.append(secondary)
        if plant.get("stageDueAt") is not None:
            key = plant.get("scheduleGroup") or "stageDue"
            action = next((fact_text(self.labels, fact) for fact in plant.get("facts", ())
                           if fact["label"] == "nextStageAction"), None)
            schedule = text(" · ".join(filter(None, (action, self.labels[key], timestamp(plant["stageDueAt"])))))
            schedule.add_css_class("caption")
            if plant.get("isStageDue"):
                schedule.add_css_class("warning")
            content.append(schedule)
        for fact in plant_status(self.labels, plant):
            prefix = "" if fact["label"] == "plantAllowedActions" else self.labels[fact["label"]] + " · "
            line = text(prefix + fact["value"])
            line.add_css_class("caption")
            if fact["label"] == "pending" and plant.get("pausedCount"):
                line.add_css_class("warning")
            content.append(line)


class ConnectedDirectoryPicker(ConnectedPicker):
    optional = True
    filter_label, sort_label, no_matches = "catalogFilter", "catalogSort", "catalogNoMatches"
    name_key, search_fields = "name", ("catalogReference", "catalogParents")
    sort_key = "catalogMostPlants"

    def __init__(self, labels, title, entries, selected, on_change):
        self.button_key = title
        locations = title == "plantLocation"
        self.all_label = "catalogAllLocations" if locations else "filterAll"
        self.search_key = "catalogSearchLocation" if locations else "catalogSearchStrain"
        self.count_key = "catalogDirectPlants" if locations else "catalogPlants"
        self.traits_key = "catalogKind" if locations else "plantTraits"
        kinds = ("journalSite", "catalogRoom", "catalogZone") if locations else (
            "trait_indica", "trait_sativa", "trait_hybrid", "trait_triploid", "trait_f1",
            "trait_feminized", "trait_regular", "trait_auto")
        self.filters = ("filterAll", "catalogWithPlants", "catalogNoPlants", *kinds)
        super().__init__(labels, entries, selected, on_change)

    def count_plants(self, entry):
        return next((int(fact["value"]) for fact in entry["facts"] if fact["label"] == self.count_key), 0)

    def groups(self, entry):
        yield "catalogWithPlants" if self.count_plants(entry) else "catalogNoPlants"
        for fact in entry["facts"]:
            if fact["label"] == self.traits_key:
                yield from fact["terms"]

    def order(self, entry, by_count):
        return -self.count_plants(entry) if by_count else 0, entry["name"].casefold(), entry["id"]

    def describe(self, content, entry):
        content.append(text(entry["name"]))
        reference = directory_reference(entry)
        terms = next((fact["terms"] for fact in entry["facts"] if fact["label"] == self.traits_key), ())
        caption = text(" · ".join([reference, *(self.labels[key] for key in terms),
                                   self.labels[self.count_key], str(self.count_plants(entry))]))
        caption.add_css_class("caption")
        content.append(caption)


class ConnectionWindow(Gtk.Window):
    def __init__(self, parent):
        super().__init__(transient_for=parent, modal=True, destroy_with_parent=True,
                         default_width=460, default_height=550, title=parent.labels["server"])
        self.labels = parent.labels
        self.worker = parent.worker
        self.account = Account(parent.engine, Keyring())
        self.pending = False
        self.password = None
        self.state = None
        self.search = ""
        self.directory_ids = {}
        self.note_site = None
        self.note_title = self.note_body = ""
        self.connect("close-request", lambda *_: self.pending)
        box = column()
        box.set_margin_start(20)
        box.set_margin_end(20)
        box.set_margin_top(20)
        box.set_margin_bottom(20)
        self.set_child(Gtk.ScrolledWindow(child=box, hscrollbar_policy=Gtk.PolicyType.NEVER))
        back = Gtk.Button(label=self.labels["modeServerReturn"], halign=Gtk.Align.START)
        back.connect("clicked", lambda _: self.close())
        self.light_references = {}
        self.tools = parent.device_tools(self, self.light_references)
        actions = Gtk.Box(spacing=12)
        actions.append(back)
        actions.append(self.tools)
        box.append(actions)
        self.message = text()
        box.append(self.message)
        self.panel = column()
        box.append(self.panel)
        self.run(self.account.request, "refresh")

    def button(self, key, callback):
        button = Gtk.Button(label=self.labels[key])
        button.connect("clicked", lambda _: callback())
        self.panel.append(button)
        return button

    def entry(self, key, secure=False, limit=320):
        entry = Gtk.Entry(placeholder_text=self.labels[key], visibility=not secure, max_length=limit)
        entry.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[key]])
        self.panel.append(entry)
        return entry

    def clear(self):
        while child := self.panel.get_first_child():
            self.panel.remove(child)

    def login(self, pairing):
        self.light_references.clear()
        self.directory_ids.clear()
        if self.password is not None:
            self.password.set_text("")
            self.password = None
        self.clear()
        self.search = ""
        self.pairing = pairing
        self.panel.append(text(self.labels["desktopPairHelp" if pairing else "serverHelp"]))
        if pairing:
            self.button("chooseQR", self.choose_image)
        self.address = self.entry("link" if pairing else "origin", pairing, 512)
        self.preview = text()
        self.panel.append(self.preview)
        if not pairing:
            self.browser = self.button("openBrowser", self.open_browser)
            self.email = self.entry("email")
            self.password = self.entry("password", True, 0)
        self.device = self.entry("deviceLabel", limit=80)
        self.device.set_text(platform.node()[:80])
        self.submit = self.button("connect" if pairing else "signIn", self.connect_server)
        self.submit.add_css_class("suggested-action")
        self.button("loginMode" if pairing else "pairMode", lambda: self.login(not pairing))
        for field in [self.address, self.device] + ([] if pairing else [self.email, self.password]):
            field.connect("changed", self.validate)
        self.validate()

    def destination(self):
        return {"link" if self.pairing else "address": self.address.get_text()}

    def validate(self, *_):
        # Resolve only parses the destination. No network request or disk access.
        address = self.address.get_text()
        self.origin = self.account.engine.connection("resolve", **self.destination()).get("origin") if address else None
        self.preview.set_text(self.origin or (self.labels["invalidLink"] if address else ""))
        if not self.pairing:
            self.browser.set_sensitive(bool(self.origin))
        ready = self.pairing or (self.email.get_text() and 0 < len(self.password.get_text()) <= 128)
        self.submit.set_sensitive(bool(self.origin and self.device.get_text().strip() and ready))

    def open_browser(self):
        def opened(_, result):
            try:
                Gio.AppInfo.launch_default_for_uri_finish(result)
            except GLib.Error:
                self.message.set_text(self.labels["noBrowser"])

        Gio.AppInfo.launch_default_for_uri_async(self.origin + "/account/security", None, None, opened)

    def choose_image(self):
        self.pick_image("chooseQR", lambda path: self.run(read_qr, path))

    def pick_image(self, key, callback, allow_pdf=False, *, parent=None):
        window = parent or self
        dialog = Gtk.FileChooserNative.new(self.labels[key], window, Gtk.FileChooserAction.OPEN,
                                           self.labels["choose"], self.labels["cancel"])
        images = Gtk.FileFilter()
        for mime in ("image/png", "image/jpeg", "image/webp"):
            images.add_mime_type(mime)
        if allow_pdf:
            images.add_mime_type("application/pdf")
        dialog.set_filter(images)

        def selected(chooser, response):
            if response == Gtk.ResponseType.ACCEPT:
                file = chooser.get_file()
                path = file.get_path() if file else None
                if key == "chooseQR":
                    self.address.set_text("")
                if path:
                    callback(Path(path))
                elif parent:
                    callback(None)
                else:
                    self.message.set_text(self.labels["storageUnavailable"])
            chooser.destroy()
            window.chooser = None

        window.chooser = dialog
        dialog.connect("response", selected)
        dialog.show()

    def connect_server(self):
        options = dict(self.destination(), label=self.device.get_text())
        if self.pairing:
            self.address.set_text("")
        else:
            options.update(email=self.email.get_text(), password=self.password.get_text())
            self.password.set_text("")
        self.run(self.account.request, "connect", **options)

    def open_workspace(self):
        from workspace import WorkspaceWindow

        if self.pending or not self.state or self.state.get("error") or self.state.get("workspaceEnabled") is not True:
            return
        WorkspaceWindow(self.get_transient_for(), "serverHome", "", connection=self).present()

    def invalidate(self, error):
        self.note_title = self.note_body = ""
        self.note_site = None
        self.state = dict(self.state, sites=[], journal=None, media=None, stock=None, workspaceEnabled=False, error=error)
        self.message.set_text(self.labels.get(error, self.labels["accessDenied"]))
        self.directory()

    def directory(self):
        self.clear()
        state = self.state
        if state.get("error") or not state.get("media"):
            self.directory_ids.clear()
        self.panel.append(text(state["origin"]))
        expires = datetime.fromisoformat(state["expiresAt"].replace("Z", "+00:00")).astimezone()
        self.panel.append(text(f'{self.labels["expiry"]} · {display_date(expires, "%x %X")}'))
        self.panel.append(text(f'{self.labels["pending"]} · {state["pending"]}'))
        if not state.get("error") and state["pending"]:
            breakdown = [f"{self.labels[key]} · {count}" for key, count in state.get("pendingBreakdown", {}).items()
                         if count > 0]
            if breakdown:
                summary = text("   ·   ".join(breakdown))
                summary.add_css_class("caption")
                self.panel.append(summary)
        self.button("refresh", lambda: self.run(self.account.request, "refresh"))
        self.button("disconnect", lambda: self.confirm(False))
        self.button("forget", lambda: self.confirm(True))
        if state.get("error"):
            return
        if state.get("workspaceEnabled") is True:
            self.button("connectedWorkspace", self.open_workspace)
        if state.get("media"):
            self.transfers(state["media"])
        if state.get("stock"):
            self.inventory(state["stock"])
        if state.get("journal"):
            self.journal(state["journal"])
        self.heading("connectedSites")
        if state["truncated"]:
            self.panel.append(text(self.labels["truncatedSites"]))
        for site in state["sites"]:
            self.panel.append(text(site))
        if not state["sites"]:
            self.panel.append(text(self.labels["serverEmpty"]))

    def heading(self, key):
        caption = text(self.labels[key])
        caption.add_css_class("title-3")
        self.panel.append(caption)

    def transfer_confirmation(self, report, creating, submit):
        report.append(text(self.labels["transferReady"]))
        label = self.labels["transferPassword"]
        password = Gtk.Entry(placeholder_text=label, visibility=False, max_length=256)
        password.update_property([Gtk.AccessibleProperty.LABEL], [label])
        report.append(password)
        action = "transferConfirmSite" if creating else "transferConfirm"
        confirm = Gtk.Button(label=self.labels[action], sensitive=False)
        report.append(confirm)
        password.connect("changed", lambda entry: confirm.set_sensitive(len(entry.get_text().strip()) >= 12))

        def confirmed(*_):
            secret = password.get_text()
            password.set_text("")
            submit(secret)

        confirm.connect("clicked", confirmed)
        return password

    def stock_action(self, kind, **fields):
        self.run(self.account.request, "refresh", stock=dict(kind=kind, **fields))

    def inventory(self, stock):
        shared = stock.get("sharedStock") or []
        report = stock.get("availability")
        reported = {row["id"] for row in report["items"]} if report else set()
        remaining = [row for row in shared if row["id"] not in reported]
        if remaining:
            self.heading("sharedBalances")
            for item in remaining:
                self.panel.append(text(item["name"]))
        if report:
            self.stock_availability(report, {row["id"] for row in shared})
        if stock["enabled"]:
            self.heading("serverStock")
            balances = stock["balances"]
            if balances is None:
                self.button("loadStock", lambda: self.stock_action("load"))
            elif balances:
                plan = stock.get("transfer")
                self.stock_composer(balances, stock.get("canCopy"), stock.get("canUpload"),
                                    plan if plan and plan["kind"] != "copyNewStock" else None)
            else:
                self.panel.append(text(self.labels["emptyBalances"]))
            if stock["truncated"]:
                self.panel.append(text(self.labels["stockLimit"]))
            plan = stock.get("transfer")
            if plan and plan["kind"] == "copyNewStock" and plan["completed"]:
                self.panel.append(text(self.labels["transferDone"]))
            if stock.get("localItems"):
                self.stock_import(stock, plan if plan and plan["kind"] == "copyNewStock" else None)
        if stock["drafts"]:
            self.heading("pendingStock")
        for draft in stock["drafts"]:
            if draft["label"]:
                key = "stockOut" if draft["kind"] == "issue" else "stockIn"
                self.panel.append(text(draft["label"]))
                self.panel.append(text(f'{self.labels[key]} · {draft["quantity"]}'))
                self.panel.append(text(f'{self.labels["stockPrevious"]} · {draft["previous"]}'))
            if draft["error"]:
                self.panel.append(text(self.labels[draft["error"]]))
            if draft["paused"]:
                if draft["version"] is not None:
                    self.button("retryStock", lambda row=draft: self.confirm_stock(row, True))
                self.button("discardStock", lambda row=draft: self.confirm_stock(row, False))

    def choice_picker(self, title, choices, selected, field="name"):
        self.panel.append(text(self.labels[title]))
        picker = Gtk.DropDown.new_from_strings([self.labels["selectTarget"], *[row[field] for row in choices]])
        picker.set_enable_search(True)
        picker.set_selected(next((i for i, row in enumerate(choices, 1) if row["id"] == selected), 0))
        picker.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[title]])
        self.panel.append(picker)
        return picker

    def stock_availability(self, report, read_only):
        body = column()
        body.append(text(self.labels["stockVisibleScope"]))
        body.append(text(f'{self.labels["stockVisibleItems"]} · {len(report["items"])}   '
                         f'{self.labels["storagePlaces"]} · {report["locationCount"]}'))
        depleted = Gtk.CheckButton(label=f'{self.labels["stockDepleted"]} · {report["depletedCount"]}')
        search = Gtk.Entry(placeholder_text=self.labels["stockSearch"], max_length=240)
        summary, results = text(), column()
        nav = Gtk.Box(spacing=8)
        previous, following = Gtk.Button(label=self.labels["previous"]), Gtk.Button(label=self.labels["next"])
        nav.append(previous)
        nav.append(following)
        for widget in (depleted, search, summary, nav, results):
            body.append(widget)
        page = 1

        def render(number):
            nonlocal page
            query = search.get_text().strip().casefold()
            rows = [row for row in report["items"] if (not depleted.get_active() or row["depleted"]) and
                    (not query or query in row["title"].casefold() or query in row["breakdown"].casefold())]
            pages = max(1, (len(rows) + 9) // 10)
            page = max(1, min(number, pages))
            nav.set_visible(pages > 1)
            previous.set_sensitive(page > 1)
            following.set_sensitive(page < pages)
            summary.set_text(self.labels["connectedMatches"].format(count=len(rows), page=page, pages=pages)
                             if rows else self.labels["emptyWorkspace"])
            while result := results.get_first_child():
                results.remove(result)
            for row in rows[(page - 1) * 10:page * 10]:
                permission = " · " + self.labels["plantReadOnly"] if row["id"] in read_only else ""
                description = text(row["title"] + "\n" + row["breakdown"] + permission)
                description.set_selectable(True)
                results.append(description)

        search.connect("changed", lambda *_: render(1))
        depleted.connect("toggled", lambda *_: render(1))
        previous.connect("clicked", lambda *_: render(page - 1))
        following.connect("clicked", lambda *_: render(page + 1))
        section = Gtk.Expander(label=self.labels["stockReport"], child=body)
        section.connect("notify::expanded", lambda *_: render(page) if section.get_expanded() else None)
        self.panel.append(section)

    def stock_import(self, stock, plan):
        self.heading("copyNewStock")
        items, locations = stock["localItems"], stock["importLocations"]
        self.panel.append(text(self.labels["stockImportInfo" if locations else "stockImportFirst"]))
        if stock["importsTruncated"]:
            self.panel.append(text(self.labels["stockImportLimit"]))
        source = self.choice_picker("stockImportSource", items, plan and plan["id"])
        if locations:
            target = self.choice_picker("stockImportLocation", locations, plan and plan["locationId"])
        else:
            target = self.entry("stockImportLocation", limit=240)
            if plan:
                target.set_text(plan["locationName"])

        field = "locationId" if locations else "locationName"

        def destination():
            if not locations:
                return target.get_text().strip()
            location = selected_row(target, locations)
            return location["id"] if location else None

        def preview():
            item = selected_row(source, items)
            value = destination()
            if item and value:
                self.stock_action("copyNewStock", id=item["id"], **{field: value})

        button = self.button("stockUploadPreview", preview)
        report, password = self.stock_report(plan if plan and not plan["completed"] else None)

        def selected(*_):
            item = selected_row(source, items)
            value = destination()
            ready = item is not None and bool(value)
            button.set_sensitive(ready)
            if password is not None:
                password.set_text("")
            report.set_visible(ready and plan is not None and item["id"] == plan["id"] and value == plan.get(field))

        source.connect("notify::selected", selected)
        target.connect("notify::selected" if locations else "changed", selected)
        selected()

    def stock_composer(self, balances, can_copy, can_upload, plan):
        picker = self.choice_picker("stockTarget", balances, plan and plan["id"], "label")
        self.panel.append(text(self.labels["stockHint"]))
        quantity = self.entry("quantity", limit=13)

        def move(kind):
            target = selected_row(picker, balances)
            if target:
                self.stock_action(kind, id=target["id"], version=target["version"], quantity=quantity.get_text())

        buttons = [self.button("stockOut", lambda: move("issue")), self.button("stockIn", lambda: move("receipt"))]

        def changed(*_):
            ready = selected_row(picker, balances) is not None and bool(quantity.get_text().strip())
            for button in buttons:
                button.set_sensitive(ready)

        picker.connect("notify::selected", changed)
        quantity.connect("changed", changed)
        changed()
        if can_copy:
            self.stock_preview(picker, balances, can_upload, plan)

    def stock_preview(self, picker, balances, can_upload, plan):
        def preview(kind):
            row = selected_row(picker, balances)
            if row:
                self.stock_action(kind, id=row["id"], version=row["version"])

        self.heading("stockTransferTitle")
        self.panel.append(text(self.labels["stockTransferInfo"]))
        buttons = [self.button("stockTransferPreview", lambda: preview("copyToLocal"))]
        if can_upload:
            self.panel.append(text(self.labels["stockUploadInfo"]))
            buttons.append(self.button("stockUploadPreview", lambda: preview("copyToServer")))
        report, password = self.stock_report(plan)

        def selected(*_):
            row = selected_row(picker, balances)
            for button in buttons:
                button.set_sensitive(row is not None)
            if password is not None:
                password.set_text("")
            report.set_visible(plan is not None and row is not None and row["id"] == plan["id"]
                               and row["version"] == plan["version"])

        picker.connect("notify::selected", selected)
        selected()

    def stock_report(self, plan):
        report = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.panel.append(report)
        password = None
        if plan:
            upload = plan["kind"] == "copyToServer"
            creating = plan["kind"] == "copyNewStock"
            if not creating:
                report.append(text(self.labels[plan["kind"]]))
            if plan.get("projection"):
                report.append(text(f'{self.labels["balance"]} · {plan["projection"]}'))
            report.append(text(f'{self.labels["stockTransferIncoming"]} · {plan["incoming"]}'))
            report.append(text(f'{self.labels["stockTransferDuplicates"]} · {plan["duplicates"]}'))
            if plan["completed"]:
                report.append(text(self.labels["transferDone"]))
            elif plan["conflict"]:
                key = "stockUploadBlocked" if upload else "stockTransferBlocked"
                report.append(text(self.labels["stockImportConflict" if creating else key]))
            elif plan.get("proof"):
                if plan["createItem"] and not creating:
                    report.append(text(self.labels["stockTransferNew"]))
                location = {}
                if creating:
                    field = "locationId" if plan.get("locationId") else "locationName"
                    location[field] = plan[field]
                password = self.transfer_confirmation(report, False, lambda secret: self.stock_action(
                    plan["kind"], id=plan["id"], version=plan["version"], proof=plan["proof"],
                    backupPassword=secret, **location,
                ))
            else:
                report.append(text(self.labels["stockTransferMatched" if upload else "stockTransferCurrent"]))

        return report, password

    def confirm_stock(self, draft, retry):
        self.clear()
        key = "retryStock" if retry else "discardStock"
        self.panel.append(text(self.labels[key + "Warning"]))
        if draft["label"]:
            self.panel.append(text(draft["label"]))
        self.button("cancel", self.directory)
        self.button(key, lambda: self.stock_action(
            "retry" if retry else "discard", id=draft["id"], version=draft["version"], attempts=draft["attempts"]
        )).add_css_class("suggested-action" if retry else "destructive-action")

    def transfer(self, kind, **fields):
        self.run(self.account.request, "refresh", media=dict(kind=kind, **fields))

    def plant_preview(self, plan):
        report = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.panel.append(report)
        report.append(text(f'{plan["site"]} · {plan["strain"]}'))
        upload = plan.get("locationId") is not None
        if not upload:
            report.append(text(self.labels["plantTransferInfo"]))
        if plan.get("attachments"):
            report.append(text(f'{self.labels["plantAttachments"]} · {plan["attachments"]}'))
            report.append(text(f'{self.labels["plantTransferSize"]} · {(plan["fileBytes"] + 1023) // 1024}'))
        if plan.get("excluded"):
            report.append(text(f'{self.labels["plantAttachmentsExcluded"]} · {plan["excluded"]}'))
        for key, field in (("plantTransferStages", "stages"), ("plantTransferIncoming", "incoming"), ("transferDuplicates", "duplicates")):
            report.append(text(f'{self.labels[key]} · {plan[field]}'))
        password = None
        if plan["completed"]:
            report.append(text(self.labels["transferDone"]))
        elif plan["conflict"]:
            report.append(text(self.labels["plantUploadBlocked" if upload else "plantTransferBlocked"]))
        elif plan.get("proof"):
            if plan["createSite"]:
                report.append(text(self.labels["transferCreate"]))
            if not upload and plan["createPlant"]:
                report.append(text(self.labels["plantTransferNew"]))
            target = dict(locationId=plan["locationId"], strainId=plan["strainId"]) if upload else dict(version=plan["version"])
            password = self.transfer_confirmation(report, False, lambda secret: self.transfer(
                "copyNewPlant" if upload else "copyPlant", id=plan["id"], proof=plan["proof"], backupPassword=secret, **target,
            ))
        return report, password

    def plant_upload(self, imports, plan):
        self.heading("copyNewPlant")
        self.panel.append(text(self.labels["plantUploadInfo"]))
        if imports["truncated"]:
            self.panel.append(text(self.labels["plantUploadLimit"]))
        options = {
            "id": ("plantSource", imports["plants"]),
            "locationId": ("plantDestination", imports["locations"]),
            "strainId": ("plantStrain", imports["strains"]),
        }
        pickers = {key: self.choice_picker(label, rows, plan and plan[key]) for key, (label, rows) in options.items()}

        def values():
            return {key: choice["id"] for key, picker in pickers.items()
                    if (choice := selected_row(picker, options[key][1])) is not None}

        preview = self.button("plantUploadPreview", lambda: self.transfer("copyNewPlant", **values()))
        if plan:
            report, password = self.plant_preview(plan)

        def selected(*_):
            current = values()
            ready = len(current) == len(options)
            preview.set_sensitive(ready)
            if plan:
                report.set_visible(ready and all(plan[key] == value for key, value in current.items()))
                if password:
                    password.set_text("")

        for picker in pickers.values():
            picker.connect("notify::selected", selected)
        selected()

    def show_facts(self, details, facts):
        while child := details.get_first_child():
            details.remove(child)
        for fact in facts:
            row = Gtk.Box(spacing=12)
            heading = text(self.labels[fact["label"]])
            heading.add_css_class("dim-label")
            row.append(heading)
            value = text(fact_text(self.labels, fact))
            value.set_xalign(1)
            value.set_hexpand(True)
            value.set_selectable(True)
            row.append(value)
            details.append(row)
        details.set_visible(bool(facts))

    def show_entry(self, details, title, entry, plant_picker, source_id=None):
        facts = [dict(label=title, value=entry["name"]), *entry["facts"]] if entry else []
        self.show_facts(details, facts)
        if entry and plant_picker:
            locations = title == "plantLocation"
            field = "locationId" if locations else "strainId"
            matches = [row for row in plant_picker.catalog if row.get(field) == entry["id"]]
            if any(row["id"] != source_id for row in matches):
                key = "catalogViewDirectPlants" if locations else "catalogViewPlants"
                button = Gtk.Button(label=self.labels[key])
                button.connect("clicked", lambda _: plant_picker.show_linked(title, entry, matches))
                details.append(button)

    def plant_links(self, details, plant, media, plant_picker):
        for field, collection, title, caption in (
            ("strainId", "strains", "strain", "catalogPlantStrain"),
            ("locationId", "locations", "plantLocation", "catalogPlantLocation"),
        ):
            identifier = plant.get(field)
            if not identifier:
                continue
            entry = next((item for item in media.get(collection, ()) if item["id"] == identifier), None)
            if entry:
                body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, margin_top=6, margin_start=16)
                self.show_entry(body, title, entry, plant_picker, plant["id"])
                details.append(Gtk.Expander(label=self.labels[caption], child=body))

    def directory_picker(self, title, entries, plant_picker):
        if not entries:
            self.directory_ids.pop(title, None)
            return
        details = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6)

        def select():
            entry = picker.current
            self.directory_ids[title] = entry["id"] if entry else None
            self.show_entry(details, title, entry, plant_picker)

        picker = ConnectedDirectoryPicker(self.labels, title, entries, self.directory_ids.get(title), select)
        self.panel.append(picker)
        self.panel.append(details)
        select()

    def dashboard(self, overview, picker):
        section = Gtk.Expander(label=self.labels["connectedDashboard"])
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.show_facts(body, overview["summary"])
        body.append(text(self.labels["connectedWateringHint"]))
        plants = {row["id"]: row for row in picker.catalog}

        def open_plant(_, plant):
            section.set_expanded(False)
            picker.clear_filters(None)
            picker.choose(plant)

        for item in overview["priorities"]:
            fact = item["reason"]
            reason = " · ".join(filter(None, (self.labels[fact["label"]], fact_text(self.labels, fact))))
            button = Gtk.Button(child=text(f'{item["label"]}\n{reason}'))
            button.connect("clicked", open_plant, plants[item["id"]])
            body.append(button)
        if overview["remaining"]:
            body.append(text(self.labels["connectedMoreDue"]))
        section.set_child(body)
        self.panel.append(section)

    def transfers(self, media):
        self.button("loadPlants", lambda: self.transfer("gallery"))
        self.button("offlineFiles", lambda: self.transfer("findFiles", search=self.search))
        plan = media.get("transfer")
        upload = plan and plan.get("locationId")
        if media.get("imports"):
            self.plant_upload(media["imports"], plan if upload else None)
        plants = media["plants"]
        if upload:
            plan = None
        picker = ConnectedPlantPicker(self.labels, plants, plan and plan["id"], lambda: select()) if plants else None
        if media.get("strains") or media.get("locations"):
            self.heading("catalogBrowse")
        self.directory_picker("strain", media.get("strains"), picker)
        self.directory_picker("plantLocation", media.get("locations"), picker)
        if plants is not None:
            self.heading("plants")
            for key, field in (("catalogLastSync", "catalogSyncedAt"), ("catalogAccessUntil", "catalogExpiresAt")):
                if media.get(field) is not None:
                    self.panel.append(text(f"{self.labels[key]} · {timestamp(media[field])}"))
        if picker:
            if media.get("overview"):
                self.dashboard(media["overview"], picker)
            self.panel.append(picker)
            details = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6)
            self.panel.append(details)

            def current():
                return picker.current

            preview = self.button("plantTransfer", lambda: self.transfer(
                "copyPlant", id=current()["id"], version=current()["version"],
            ))
            if plan:
                report, password = self.plant_preview(plan)

            maintain = self.button("maintenance", lambda: self.edit_care(current(), "maintenance"))
            water = self.button("watering", lambda: self.edit_care(current(), "watering"))
            hint = text(self.labels["photoHint"])
            self.panel.append(hint)
            upload = self.button("attach", lambda: self.choose_attachment(
                dict(kind="addPhoto", id=current()["id"], version=current()["version"])
            ))

            def select():
                plant = current() or {}
                facts = plant.get("facts") or ([dict(label="photoTarget", value=plant["label"])] if plant else [])
                summary = [fact for fact in facts if fact["label"] != "plannedWatering"]
                self.show_facts(details, [*plant_status(self.labels, plant), *summary])
                self.plant_links(details, plant, media, picker)
                preview.set_visible(plant.get("canCopy", False))
                if plan:
                    report.set_visible(plant.get("id") == plan["id"] and plant.get("version") == plan["version"])
                    if password:
                        password.set_text("")
                maintain.set_visible(plant.get("canMaintain", False))
                water.set_visible(plant.get("canWater", False))
                hint.set_visible(plant.get("canAttach", False))
                upload.set_visible(plant.get("canAttach", False))

            select()
        elif plants is not None:
            self.panel.append(text(self.labels["galleryEmpty"]))
        if media["truncated"]:
            self.panel.append(text(self.labels["galleryTruncated"]))
        if media["careDrafts"]:
            self.heading("pendingCare")
            for draft in media["careDrafts"]:
                self.pending_care(draft)
        if media["uploads"]:
            self.heading("pendingPhotos")
        for upload in media["uploads"]:
            self.pending_photo(upload)
        if media["files"]:
            self.heading("offlineFiles")
            if not media["partial"]:
                self.panel.append(text(self.labels["exportHint"]))
            for file in media["files"]:
                self.panel.append(text(file["label"]))
                if not media["partial"]:
                    self.button("export", lambda file=file: self.transfer("export", id=file["id"]))
            if media["partial"]:
                self.button("resume", lambda: self.transfer("resume"))
            self.button("clearFiles", lambda: self.confirm_transfer("clearFiles"))
        if media["results"] is not None:
            self.library(media["results"])

    def choose_attachment(self, action):
        care = action["kind"] != "addPhoto"

        def send(path):
            error = "careFileHint" if care else "photoHint"
            data = read_attachment(path)
            if not data:
                return {"error": error}
            return self.account.request("refresh", photo=data, media=action)

        self.pick_image("careWithFile" if care else "attach", lambda path: self.run(send, path), allow_pdf=care)

    def edit_care(self, plant, kind):
        self.clear()
        self.heading(kind)
        self.panel.append(text(plant["label"]))
        choices = []
        if kind == "maintenance":
            field = self.entry("careType", limit=80)
        else:
            self.panel.append(text(self.labels["waterLiters"]))
            field = self.entry("waterLiters", limit=13)
            field.set_text(plant["waterLiters"] or "")
            self.panel.append(text(self.labels["careRecipe" if plant["products"] else "carePlain"]))
            for product in plant["products"]:
                self.panel.append(text(product["name"]))
                picker = Gtk.DropDown.new_from_strings(
                    [self.labels["careSkip"]] + [item["name"] for item in product["balances"]]
                )
                picker.update_property([Gtk.AccessibleProperty.LABEL], [product["name"]])
                self.panel.append(picker)
                caption = text(f'{self.labels["careDose"]} ({product["unit"]}/L)')
                self.panel.append(caption)
                dose = self.entry("careDose", limit=13)
                dose.set_text(product["dose"])
                dose.set_visible(False)
                caption.set_visible(False)
                picker.connect("notify::selected", lambda widget, _, c=caption, d=dose: (
                    c.set_visible(widget.get_selected() > 0), d.set_visible(widget.get_selected() > 0)
                ))
                choices.append((product, picker, dose))
        comment = self.entry("careComment", limit=2000)

        def record(attach):
            action = dict(kind=kind, id=plant["id"], version=plant["version"], comment=comment.get_text())
            if kind == "maintenance":
                action["maintenanceType"] = field.get_text()
            else:
                action["liters"] = field.get_text()
                action["products"] = [
                    dict(itemId=item["id"], balanceId=item["balances"][source.get_selected() - 1]["id"],
                         dose=value.get_text())
                    for item, source, value in choices if 0 < source.get_selected() <= len(item["balances"])
                ]
            if (kind == "maintenance" or action.get("products")) and not field.get_text().strip():
                self.message.set_text(self.labels["careInvalid"])
                return
            if attach:
                self.choose_attachment(action)
            else:
                self.transfer(**action)

        self.button("careSave", lambda: record(False)).add_css_class("suggested-action")
        if plant["canAttach"]:
            self.button("careWithFile", lambda: record(True))
            self.panel.append(text(self.labels["careFileHint"]))
        self.button("cancel", self.directory)

    def pending_care(self, item):
        name = item["label"] or self.labels["careUnknown"]
        self.panel.append(text(name))
        self.panel.append(text(timestamp(item["createdAt"])))
        if item["kind"]:
            self.panel.append(text(self.labels[item["kind"]]))
        if item["detail"]:
            self.panel.append(text(item["detail"]))
            name += "\n" + item["detail"]
        if item["attached"]:
            self.panel.append(text(self.labels["careAttached"]))
        if item["error"]:
            self.panel.append(text(self.labels[item["error"]]))
        if item["retryAt"]:
            self.panel.append(text(self.labels["retryAt"] + " " + timestamp(item["retryAt"])))
        if item["paused"]:
            identity = dict(id=item["id"], attempts=item["attempts"])
            if item["version"] is not None:
                self.button("retryCare", lambda: self.confirm_transfer(
                    "retryCare", name, version=item["version"], **identity
                ))
            self.button("discardCare", lambda: self.confirm_transfer("discardCare", name, **identity))

    def pending_photo(self, item):
        self.panel.append(text(item["label"] or self.labels["photoUnavailable"]))
        self.panel.append(text(timestamp(item["createdAt"])))
        if item["error"]:
            self.panel.append(text(self.labels[item["error"]]))
        if item["retryAt"]:
            self.panel.append(text(self.labels["retryAt"] + " " + timestamp(item["retryAt"])))
        if item["paused"]:
            identity = dict(id=item["id"], attempts=item["attempts"])
            if item["version"] is not None:
                self.button("retryPhoto", lambda: self.confirm_transfer(
                    "retryPhoto", item["label"], version=item["version"], **identity
                ))
            self.button("discardPhoto", lambda: self.confirm_transfer("discardPhoto", item["label"], **identity))

    def confirm_transfer(self, kind, name=None, **fields):
        self.clear()
        self.panel.append(text(self.labels[kind + "Warning"]))
        if name:
            self.panel.append(text(name))
        self.button("cancel", self.directory)
        self.button(kind, lambda: self.transfer(kind, **fields)).add_css_class(
            "suggested-action" if kind in ("retryPhoto", "retryCare") else "destructive-action"
        )

    def library(self, files):
        search = self.entry("fileSearch", limit=120)
        search.set_text(self.search)

        def find(*_):
            self.search = search.get_text()
            self.transfer("findFiles", search=self.search)

        self.button("findFiles", find)
        search.connect("activate", find)
        self.panel.append(text(self.labels["filesHint" if files else "filesEmpty"]))
        if not files:
            return
        choices = {}

        def selected():
            return [key for key, check in choices.items() if check.get_active()]

        def update(*_):
            ids = selected()
            download.set_sensitive(bool(ids))
            for check in choices.values():
                check.set_sensitive(check.get_active() or len(ids) < 4)

        for file in files:
            check = Gtk.CheckButton(child=text(file["label"]))
            check.connect("toggled", update)
            choices[file["id"]] = check
            self.panel.append(check)
        download = self.button("download", lambda: self.transfer("download", ids=selected()))
        update()

    def journal(self, journal):
        self.heading("serverJournal")
        if journal["offline"]:
            self.panel.append(text(self.labels["offlineJournal"]))
        for field in ("lastSync", "lastUpload"):
            if journal.get(field) is not None:
                self.panel.append(text(f"{self.labels[field]} · {timestamp(journal[field])}"))
        if journal["targets"]:
            self.composer(journal)
        elif not journal["offline"]:
            key = "transferNoSource" if journal.get("creatingFirstSite") else "transferNoTarget"
            self.panel.append(text(self.labels[key]))
        if journal["drafts"]:
            self.heading("pendingNotes")
        for draft in journal["drafts"]:
            self.note(draft)
        self.heading("recentNotes")
        for note in journal["entries"]:
            self.note(note)
        if not journal["entries"]:
            self.panel.append(text(self.labels["emptyServerJournal"]))

    def composer(self, journal):
        targets = journal["targets"]
        ids = [site["id"] for site in targets]
        creating = journal.get("creatingFirstSite", False)
        if self.note_site not in ids:
            self.note_site = None if self.note_title or self.note_body else ids[0]
        picker = self.choice_picker("standaloneSource" if creating else "journalSite", targets, self.note_site)

        def select(*_):
            row = selected_row(picker, targets)
            self.note_site = row["id"] if row else None

        picker.connect("notify::selected", select)
        if creating:
            self.copy_notes(picker, journal.get("transfer"), creating=True)
            return
        title = self.entry("noteTitle", limit=160)
        title.set_text(self.note_title)
        self.panel.append(text(self.labels["noteBody"]))
        body = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, height_request=80)
        body.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["noteBody"]])
        content = body.get_buffer()
        content.set_text(self.note_body)
        self.panel.append(body)
        save = self.button("queueNote", lambda: self.change(
            kind="add", siteId=self.note_site, title=self.note_title, body=self.note_body
        ))

        def update(*_):
            self.note_title = title.get_text()
            self.note_body = content.get_text(*content.get_bounds(), False)
            save.set_sensitive(bool(self.note_site and self.note_title.strip() and self.note_body.strip()
                                    and len(self.note_body) <= 2000))

        picker.connect("notify::selected", update)
        title.connect("changed", update)
        content.connect("changed", update)
        update()
        if not journal["offline"]:
            self.copy_notes(picker, journal.get("transfer"))

    def copy_notes(self, picker, plan, creating=False):
        self.heading("transferTitle")
        self.panel.append(text(self.labels["transferInitialize" if creating else "transferInfo"]))
        kinds = ("copyToNewSite",) if creating else ("copyToLocal", "copyToServer")
        previews = [
            self.button(key, lambda kind=key: self.change(kind=kind, siteId=self.note_site))
            for key in kinds
        ]
        report = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.panel.append(report)
        password = None
        if plan:
            report.append(text(f'{plan["site"]} · {self.labels[plan["kind"]]}'))
            for field in ("incoming", "duplicates", "conflicts"):
                report.append(text(f'{self.labels["transfer" + field.title()]} · {plan[field]}'))
            if plan["completed"]:
                report.append(text(self.labels["transferDone"]))
            elif plan["conflicts"]:
                report.append(text(self.labels["transferBlocked"]))
            elif plan.get("proof"):
                if plan["createSite"] and not creating:
                    report.append(text(self.labels["transferCreate"]))
                password = self.transfer_confirmation(report, creating, lambda secret: self.change(
                    kind=plan["kind"], siteId=plan["siteId"], proof=plan["proof"], backupPassword=secret,
                ))

        def selected(*_):
            for preview in previews:
                preview.set_sensitive(self.note_site is not None)
            if password is not None:
                password.set_text("")
            report.set_visible(plan is not None and self.note_site == plan["siteId"])

        picker.connect("notify::selected", selected)
        selected()

    def change(self, **action):
        self.run(self.account.request, "refresh", journal=action)

    def note(self, item):
        self.panel.append(Gtk.Separator())
        name = item["site"] or self.labels["siteUnavailable"]
        self.panel.append(text(f'{name} · {timestamp(item["occurredAt"])}'))
        if item["site"]:
            self.panel.append(text(item["title"]))
            self.panel.append(text(item["body"]))
            if item.get("error"):
                self.panel.append(text(self.labels[item["error"]]))
        if item.get("retryAt"):
            self.panel.append(text(f'{self.labels["retryAt"]} {timestamp(item["retryAt"])}'))
        if item["paused"]:
            identity = dict(id=item["id"], attempts=item["attempts"])
            if item["site"] and item.get("error") != "draftDamaged":
                self.button("retry", lambda: self.change(kind="retry", **identity))
            self.button("discard", lambda: self.confirm_discard(identity))

    def confirm_discard(self, identity):
        self.clear()
        self.panel.append(text(self.labels["discardWarning"]))
        self.button("cancel", self.directory)
        self.button("discard", lambda: self.change(kind="discard", **identity)).add_css_class("destructive-action")

    def confirm(self, local):
        self.clear()
        self.panel.append(text(self.labels["forgetWarning" if local else "disconnectWarning"]))
        if self.state["pending"]:
            self.panel.append(text(self.labels["pendingWarning"]))
        self.button("cancel", self.directory)
        self.button("forget" if local else "disconnect", lambda: self.run(
            self.account.request, "disconnect", localOnly=local, confirmPending=self.state["pending"] > 0
        )).add_css_class("destructive-action")

    def run(self, action, *args, **kwargs):
        if self.pending:
            return
        self.pending = True
        self.submitting = kwargs.get("journal", {}).get("kind") == "add"
        self.message.set_text(self.labels["busy"])
        self.panel.set_sensitive(False)
        future = self.worker.submit(action, *args, **kwargs)
        future.add_done_callback(lambda result: GLib.idle_add(self.finish, result))

    def finish(self, future):
        self.pending = False
        self.panel.set_sensitive(True)
        try:
            result = future.result()
        except (OSError, ValueError, ImportError, RuntimeError):
            result = {"error": "storageUnavailable"}
        state = result.get("state") or {}
        error = result.get("error") or state.get("error") or state.get("issue")
        if not state.get("journal") or (self.submitting and state.get("accepted")):
            self.note_title = self.note_body = ""
            self.note_site = None
        self.message.set_text(self.labels[error] if error else "")
        if "link" in result:
            self.address.set_text(result["link"])
        elif result.get("error"):
            if self.state:
                self.invalidate(error)
            elif not self.panel.get_first_child():
                self.button("unlock", lambda: self.run(self.account.request, "refresh"))
        else:
            self.state = result.get("state")
            self.get_transient_for().remember_server(bool(self.state))
            if self.state:
                self.directory()
                copy = (self.state.get("media") or {}).pop("export", None)
                if copy:
                    save_copy(self, self.message, copy)
            else:
                self.login(True)
        return GLib.SOURCE_REMOVE

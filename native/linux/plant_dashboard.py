"""Local plant browser and editor. Filtering and totals belong to the shared engine."""

from itertools import groupby
from datetime import datetime
import threading

from gi.repository import GLib, Gtk, Pango

from cards import card_time, caption, card_heading, cover, icon, short_label, stage_summary, stage_timing
from display_locale import display_date, display_number
from schedule import reminder_details
from strain_catalog import StrainCatalog, traits_label
from workspace import WorkspaceWindow


class ReadingSuggestionButton(Gtk.Button):
    def __init__(self, owner):
        super().__init__(visible=False)
        self.owner = owner
        self.connect("clicked", self.open_suggestions)

    def show_for(self, plant):
        reading = plant.get("readingSuggestion")
        self.set_visible(bool(reading))
        if not reading:
            return
        self.plant_id = plant["id"]
        labels = self.owner.labels
        action = labels[reading["action"]]
        comparison = "<" if reading["direction"] == "belowThreshold" else ">"
        value, threshold = reading["value"], reading["threshold"]
        stamp = display_date(datetime.fromtimestamp(reading["measuredAt"] / 1000), "%x %H:%M")
        source = f'{stamp} · {reading["channel"]}'
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        body.append(Gtk.Label(label=f"{action} · {value} {comparison} {threshold}", xalign=0, wrap=True))
        body.append(short_label(source, "caption", "dim-label"))
        self.set_child(body)
        self.set_tooltip_text(labels["readingSuggestions"])
        name = " · ".join((labels["readingSuggestions"], plant["name"] or plant["strain"], action,
                           value, labels[reading["direction"]], threshold, source))
        self.update_property([Gtk.AccessibleProperty.LABEL], [name])

    def open_suggestions(self, *_):
        if not self.owner.pending and not self.owner.closed and not self.owner.batch.toggle.get_active():
            WorkspaceWindow(self.owner, "plantSuggestions", self.plant_id).present()


STAGE_GLYPHS = {
    "🌰": "seed", "🌱": "sprout", "🌿": "leaf", "🌸": "flower", "🪴": "pot",
    "✂️": "scissors", "🧺": "harvest", "👕": "hanger", "🗄️": "rack", "🫙": "jar",
    "⏳": "hourglass", "📦": "archive", "🕒": "clock", "💧": "water", "💦": "humidity",
    "💡": "light", "🌀": "fan", "🚰": "pump", "📡": "sensor", "🗃️": "box",
    "📷": "camera", "📓": "journal", "💬": "message", "🔔": "bell", "🔄": "refresh", "➡️": "arrow",
}


def plant_stage_title(item, labels):
    return item.get("stageName") or labels.get(item["stage"], item["stage"])


def plant_stage_icon(item):
    # The engine sends glyphs. Render the web symbols even without an emoji font.
    return STAGE_GLYPHS.get(item.get("stageIcon"), "refresh")


def stage_end(item):
    if item["stage"] not in ("planned", "archived", "maturation") and not item.get("stageIndefinite"):
        return item.get("stageDueAt")
    return None


def append_reminder(parent, item, labels):
    due = item.get("nextDueAt")
    if due is None or not item.get("nextReminder"):
        return
    stage = item.get("nextReminderStage")
    info, overdue = reminder_details(labels, due, stage, item.get("nextReminderStageName"))
    same = item.get("sameReminderAsStage") and stage_end(item) is not None
    title = labels["cycleReminder" if same else "nextReminder"] + " · " + item["nextReminder"]
    parent.append(caption("bell", title, overdue))
    if not same:
        parent.append(short_label(info, "caption", "warning" if overdue else "dim-label"))


def plant_summary(item, labels, pot):
    summary = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5, css_classes=["plant-summary"])
    planned = item["stage"] == "planned"
    started = None if planned else item.get("stageStartedAt")
    due = stage_end(item)
    stage = Gtk.Box(spacing=8, css_classes=["stage-summary"])
    stage.append(icon(plant_stage_icon(item)))
    stage.append(short_label(plant_stage_title(item, labels), "heading"))
    if item.get("name") and item["name"] != item["strain"]:
        stage.append(icon("strain"))
        stage.append(short_label(item["strain"]))
    age, _ = stage_timing(labels, started, due)
    if age:
        stage.append(icon("clock", 14))
        stage.append(Gtk.Label(label=age, css_classes=["caption"]))
    summary.append(stage)
    append_reminder(summary, item, labels)
    facts = Gtk.FlowBox(homogeneous=True, row_spacing=6, column_spacing=8, selection_mode=Gtk.SelectionMode.NONE,
                        min_children_per_line=1, css_classes=["plant-metrics"])

    def metric(symbol, key, value, warning=False):
        tile = Gtk.Box(spacing=8, css_classes=["stage-summary"])
        tile.append(icon(symbol))
        text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2)
        text.append(short_label(labels[key], "caption", "dim-label"))
        text.append(short_label(value, "warning" if warning else "heading"))
        tile.append(text)
        facts.append(tile)

    def date(symbol, key, stamp):
        if (moment := card_time(stamp)) is not None:
            metric(symbol, key, display_date(moment, "%x %H:%M"), key == "stageDue" and moment < datetime.now())

    if not planned:
        date("seed", "sownAt", item.get("sownAt"))
        date("sprout", "cuttingTakenAt", item.get("cuttingTakenAt"))
        if started not in (item.get("sownAt"), item.get("cuttingTakenAt")):
            date("calendar", "stageSince", started)
        if item.get("stageIndefinite") and item["stage"] not in ("archived", "maturation"):
            metric("clock", "stageDue", labels["serverIndefiniteStage"])
        else:
            date("clock", "stageDue", due)
    if pot is not None:
        facts.append(pot)
    if not planned:
        date("water", "connectedLastWatering", item.get("lastWatering"))
    if weight := item.get("harvestWeightGrams"):
        metric("harvest", "harvestWeightGrams", display_number(weight))
    if facts.get_first_child():
        facts.set_max_children_per_line(min(5, facts.get_last_child().get_index() + 1))
        summary.append(facts)
    return summary


def plant_row(item, labels, edit, grouped, suggestion):
    line = Gtk.Box(spacing=12, margin_start=10, margin_end=10, margin_top=10, margin_bottom=10,
                   orientation=Gtk.Orientation.VERTICAL if grouped else Gtk.Orientation.HORIZONTAL)
    line.append(cover(item.get("cover"), compact=not grouped))
    detail = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True)
    name = item["name"] or item["strain"]
    top = card_heading(name, item["id"])
    detail.append(top)
    if item["name"]:
        detail.append(caption("strain", item["strain"]))
    if summary := traits_label(item, labels):
        detail.append(caption("seed", summary))
    if not grouped and item.get("room"):
        detail.append(caption("location", "  ›  ".join(filter(None, (item["room"], item.get("zone"))))))
    stage_summary(detail, labels, plant_stage_title(item, labels), symbol=plant_stage_icon(item),
                  since=item.get("stageStartedAt") if item["stage"] != "planned" else None,
                  due=stage_end(item), watered=item.get("lastWatering"))
    append_reminder(detail, item, labels)
    if hint := item.get("wateringHint"):
        detail.append(caption("water", labels[hint]))
    if suggestion:
        detail.append(suggestion)
    line.append(detail)
    button = Gtk.Button(tooltip_text=labels["editPlant"], valign=Gtk.Align.CENTER)
    if grouped:
        button.set_child(icon("edit"))
        button.add_css_class("flat")
    else:
        button.set_label(labels["edit"])
    button.update_property([Gtk.AccessibleProperty.LABEL], [labels["editPlant"] + " · " + name])
    button.connect("clicked", lambda _: edit(item))
    actions = top if grouped else line
    actions.append(button)
    arrow = icon("chevronRight")
    actions.append(arrow)
    return line, button, arrow


class Dashboard(Gtk.Box):
    filters = {"all": "filterAll", "active": "filterActive", "planned": "planned",
               "due": "filterDue", "maturation": "maturation", "archived": "archived"}
    sorts = ("recent", "name", "due")

    def __init__(self, owner):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        self.owner = owner
        self.site = None
        self.paused = True
        self.filter = "all"
        self.counters = {}
        self.values = {}
        labels = owner.labels
        grid = Gtk.Grid(column_homogeneous=True, column_spacing=12, row_spacing=12)
        symbols = {"all": "layoutGrid", "active": "leaf", "planned": "seed",
                   "due": "bell", "maturation": "hourglass", "archived": "archive"}
        for index, (key, title) in enumerate(self.filters.items()):
            line = Gtk.Box(spacing=6)
            line.append(icon(symbols[key], 18))
            line.append(short_label(labels[title]))
            self.values[key] = Gtk.Label(label="0", css_classes=["heading"])
            line.append(self.values[key])
            button = Gtk.ToggleButton(child=line)
            if index:
                button.set_group(self.counters["all"])
            button.connect("toggled", self.toggle, key)
            self.counters[key] = button
            grid.attach(button, index % 3, index // 3, 1, 1)
        self.append(grid)
        tools = Gtk.Box(spacing=8)
        self.search = Gtk.SearchEntry(placeholder_text=labels["searchPlants"], hexpand=True)
        self.search.connect("search-changed", self.reload)
        self.search.connect("activate", self.reload)
        tools.append(self.search)
        self.order = Gtk.DropDown.new_from_strings([labels["sortRecent"], labels["sortName"], labels["sortDue"]])
        self.order.update_property([Gtk.AccessibleProperty.LABEL], [labels["sortPlants"]])
        self.order.connect("notify::selected", self.reload)
        tools.append(self.order)
        self.group_locations = Gtk.ToggleButton(icon_name="mark-location-symbolic", active=True,
                                                tooltip_text=labels["groupByLocation"])
        self.group_locations.update_property([Gtk.AccessibleProperty.LABEL], [labels["groupByLocation"]])
        self.group_locations.connect("toggled", self.reload)
        tools.append(self.group_locations)
        self.reset = Gtk.Button(icon_name="edit-clear-all-symbolic", tooltip_text=labels["clearFilters"])
        self.reset.connect("clicked", lambda _: self.clear())
        tools.append(self.reset)
        self.append(tools)
        self.strain_id = None
        self.strain_scope = Gtk.Box(spacing=8, visible=False)
        self.all_strains = Gtk.Button(label=labels["catalogAllPlants"])
        self.all_strains.connect("clicked", lambda _: self.clear())
        self.strain_scope.append(self.all_strains)
        self.strain_scope.append(icon("strain"))
        self.strain_name = short_label("", "heading")
        self.strain_scope.append(self.strain_name)
        self.append(self.strain_scope)
        self.location = None
        self.return_page = 1
        self.strips = []
        self.collapsed = set()
        self.back_to_groups = Gtk.Button(label=labels["plantGalleryBack"])
        self.back_to_groups.connect("clicked", self.leave_location)
        self.scope = Gtk.Box(spacing=8, visible=False)
        self.scope.append(self.back_to_groups)
        self.scope_title = short_label("", "heading")
        self.scope.append(self.scope_title)
        self.append(self.scope)
        self.last = None

    def toggle(self, button, key):
        if button.get_active():
            self.filter = key
            self.reload()

    def criteria(self):
        grouped = self.group_locations.get_active() and self.location is None
        return dict(search=self.search.get_text(), filter=self.filter, sort=self.sorts[self.order.get_selected()],
                    groupByLocation=grouped, gallery=grouped, location=self.location, strainId=self.strain_id)

    def set_strain(self, record=None):
        self.strain_id = record["id"] if record else None
        self.strain_scope.set_visible(record is not None)
        name = record["name"] if record else ""
        self.strain_name.set_text(name)
        self.strain_name.set_tooltip_text(name)

    def set_location(self, location=None):
        self.location = location
        self.scope.set_visible(location is not None)
        self.group_locations.set_visible(location is None)
        if location is not None:
            title = self.location_name(location.get("room"), location.get("zone"))
            self.scope_title.set_text(title)
            self.scope_title.set_tooltip_text(title)

    def enter_location(self, _, room, zone):
        if self.owner.pending or self.owner.batch.toggle.get_active():
            return
        self.return_page = self.owner.page
        self.set_location(dict(room=room, zone=zone))
        self.owner.run(1)

    def leave_location(self, *_):
        if not self.owner.pending and self.location is not None:
            self.set_location()
            self.owner.run(self.return_page)

    def reload(self, *_):
        if self.paused or self.owner.depth != 1 or self.owner.closed or self.criteria() == self.last:
            return
        if not self.owner.pending:
            self.owner.run(1)

    def clear(self, refresh=True):
        self.paused = True
        self.set_location()
        self.set_strain()
        self.search.set_text("")
        self.order.set_selected(0)
        self.counters["all"].set_active(True)
        self.paused = False
        if refresh:
            self.reload()

    def open(self, site):
        if self.site != site:
            self.site = site
            self.collapsed.clear()
            self.clear(False)

    def request(self, page):
        self.last = self.criteria()
        return dict(operation="listPlants", siteId=self.site, page=page, includeCovers=True, **self.last)

    def location_name(self, room, zone):
        labels = self.owner.labels
        return f'{room}  ›  {zone or labels["noZone"]}' if room else labels["siteLevel"]

    def expand_row(self, button, cards):
        opened = button.get_active()
        cards.arrow.set_from_icon_name("pan-down-symbolic" if opened else "pan-end-symbolic")
        cards.scroll.set_visible(opened)
        if not self.owner.batch.toggle.get_active():
            if opened:
                self.collapsed.discard(cards.location)
            else:
                self.collapsed.add(cards.location)

    def group_rows(self, plants):
        def location(item):
            return item.get("room"), item.get("zone")

        for (room, zone), items in groupby(plants, location):
            group = list(items)
            title = self.location_name(room, zone)
            total = group[0]["locationTotal"]
            header = Gtk.Box(spacing=8)
            header.append(icon("zone" if zone else "building" if room else "home"))
            header.append(short_label(title, "heading"))
            header.append(Gtk.Label(label=str(total), css_classes=["dim-label"]))

            line = Gtk.Box(spacing=12, margin_bottom=12)
            cards = Gtk.FlowBox(homogeneous=True, column_spacing=12, selection_mode=Gtk.SelectionMode.NONE,
                                min_children_per_line=len(group), max_children_per_line=len(group))
            cards.update_property([Gtk.AccessibleProperty.LABEL], [title])
            cards.connect("child-activated", self.owner.open_row)
            cards.connect("selected-children-changed", self.owner.batch.selection_changed)
            for plant in group:
                card = Gtk.FlowBoxChild(width_request=320, css_classes=["plant-card"])
                self.owner.populate_plant(card, plant, grouped=True)
                cards.insert(card, -1)
            line.append(cards)
            cards.more = None
            if total > len(group):
                text = self.owner.labels["plantGalleryAll"]
                more = Gtk.Button(label=text, valign=Gtk.Align.CENTER, margin_end=6)
                more.update_property([Gtk.AccessibleProperty.LABEL], [f"{text} · {title} · {total}"])
                more.connect("clicked", self.enter_location, room, zone)
                cards.more = more
                line.append(more)
            self.strips.append(cards)
            cards.location = (room, zone)
            cards.arrow = Gtk.Image()
            header.append(cards.arrow)
            cards.heading = Gtk.ToggleButton(child=header, active=cards.location not in self.collapsed,
                                             css_classes=["location-header"])
            cards.heading.update_property([Gtk.AccessibleProperty.LABEL], [f"{title} · {total}"])
            cards.scroll = Gtk.ScrolledWindow(child=line, vscrollbar_policy=Gtk.PolicyType.NEVER)
            cards.heading.connect("toggled", self.expand_row, cards)
            self.expand_row(cards.heading, cards)
            panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
            panel.append(cards.heading)
            panel.append(cards.scroll)
            self.owner.sites.append(Gtk.ListBoxRow(child=panel, selectable=False, activatable=False))

    def show_counts(self, counts):
        for key, value in self.values.items():
            total = str(counts["total" if key == "all" else key])
            value.set_text(total)
            self.counters[key].update_property([Gtk.AccessibleProperty.LABEL],
                                               [self.owner.labels[self.filters[key]] + " · " + total])


class PlantEditor(Gtk.Window):
    def __init__(self, owner, plant=None):
        self.owner = owner
        self.plant = plant
        labels = owner.labels
        super().__init__(title=labels["editPlant" if plant else "addPlant"], modal=True, transient_for=owner,
                         default_width=400, resizable=False, destroy_with_parent=True)
        self.pending = None
        self.connect("close-request", lambda *_: bool(self.pending))
        layout = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_top=18, margin_bottom=18,
                         margin_start=18, margin_end=18)
        self.set_child(layout)
        layout.append(short_label(owner.parents[0][0], "heading"))
        self.fields = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        layout.append(self.fields)

        def field(key, entry):
            title = Gtk.Label(label=labels[key], xalign=0, width_chars=20)
            line = Gtk.Box(spacing=8)
            entry.set_hexpand(True)
            entry.update_property([Gtk.AccessibleProperty.LABEL], [labels[key]])
            line.append(title)
            line.append(entry)
            self.fields.append(line)
            return entry

        def text(key, attr):
            initial = plant or owner.dashboard.location or {}
            return field(key, Gtk.Entry(text=initial.get(attr) or "", activates_default=True, max_length=120))

        self.strain = text("strain", "strain")
        self.strain.set_editable(not plant)
        if not plant:
            self.strain.set_text(owner.dashboard.strain_name.get_text())
            choose = Gtk.Button(icon_name="system-search-symbolic", tooltip_text=labels["searchStrains"])
            choose.connect("clicked", lambda _: StrainCatalog(owner, select=self.strain.set_text, parent=self).present())
            self.strain.get_parent().append(choose)
        self.name = text("plantName", "name")
        self.room = text("room", "room")
        self.zone = text("zone", "zone")
        if not plant:
            self.quantity = field("batchQuantity", Gtk.SpinButton.new_with_range(1, 50, 1))
            self.quantity.set_numeric(True)
        self.status = Gtk.Label(xalign=0, wrap=True, visible=False, css_classes=["error"])
        layout.append(self.status)
        actions = Gtk.Box(spacing=8, halign=Gtk.Align.END)
        cancel = Gtk.Button(label=labels["cancel"])
        cancel.connect("clicked", self.cancel)
        actions.append(cancel)
        self.save = Gtk.Button(label=labels["save" if plant else "addPlant"], css_classes=["suggested-action"])
        self.save.connect("clicked", self.submit)
        actions.append(self.save)
        layout.append(actions)
        self.set_default_widget(self.save)

    def cancel(self, *_):
        if self.pending:
            self.pending.set()
        else:
            self.close()

    def submit(self, *_):
        if self.pending or self.owner.closed:
            return
        request = dict(name=self.name.get_text(), room=self.room.get_text(), zone=self.zone.get_text())
        if self.plant:
            request.update(operation="updatePlant", plantId=self.plant["id"])
        else:
            self.quantity.update()
            request.update(operation="createPlant", siteId=self.owner.parents[0][1],
                           strain=self.strain.get_text(), quantity=self.quantity.get_value_as_int())
        self.save.grab_focus()
        self.fields.set_sensitive(False)
        self.save.set_sensitive(False)
        self.pending = threading.Event()
        job = self.owner.worker.submit(self.owner.engine.execute, request, self.pending)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future))

    def finish(self, future):
        self.pending = None
        if self.owner.closed:
            return False
        try:
            error = future.result().get("error")
        except (ValueError, OSError):
            error = "storageUnavailable"
        if error:
            self.status.set_text(self.owner.labels.get(error, self.owner.labels["storageUnavailable"]))
            self.status.set_visible(True)
            self.fields.set_sensitive(True)
            self.save.set_sensitive(True)
            return False
        self.close()
        if not self.plant:
            self.owner.dashboard.clear(False)
        self.owner.run(self.owner.page if self.plant else 1)
        return False


class BatchBar(Gtk.Box):
    def __init__(self, owner):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8, visible=False)
        self.owner = owner
        self.labels = owner.labels
        self.toggle = Gtk.ToggleButton(label=self.labels["selectPlants"])
        self.toggle.connect("toggled", self.toggle_mode)
        self.count = Gtk.Label(xalign=0, hexpand=True)
        self.all = Gtk.Button(label=self.labels["selectPage"])
        self.all.connect("clicked", self.select_page)
        self.restoring = False
        line = Gtk.Box(spacing=8)
        line.append(self.count)
        line.append(self.all)
        self.append(line)
        self.operations = Gtk.Box(spacing=8, homogeneous=True)
        for key, kind in (("movePlants", "move"), ("recordStage", "stage"), ("addReminder", "reminder")):
            button = Gtk.Button(label=self.labels[key])
            button.connect("clicked", self.open_dialog, kind)
            self.operations.append(button)
        self.append(self.operations)
        self.care = Gtk.Box(spacing=8, homogeneous=True)
        for key in ("wateringPlain", "wateringWithFertilizer", "maintenance"):
            button = Gtk.Button(label=self.labels[key])
            button.get_child().set_wrap(True)
            button.get_child().set_justify(Gtk.Justification.CENTER)
            button.connect("clicked", self.open_dialog, key)
            button.care_key = key
            self.care.append(button)
        self.append(self.care)
        # Remember only immutable IDs and the actions available to each plant.
        self.selected = {}
        self.selection_handler = owner.sites.connect("selected-rows-changed", self.selection_changed)

    def toggle_mode(self, button):
        active = button.get_active()
        self.toggle.set_label(self.labels["cancelSelection" if active else "selectPlants"])
        self.selected.clear()
        self.set_visible(active)
        self.owner.action.set_visible(not active and not self.owner.browsing_files)
        self.restore_page()

    def lists(self):
        return self.owner.dashboard.strips or [self.owner.sites]

    def select_page(self, *_):
        self.restoring = True
        try:
            for view in self.lists():
                view.select_all()
        finally:
            self.restoring = False
        self.selection_changed()

    def restore_page(self):
        active = self.toggle.get_active()
        self.restoring = True
        try:
            for view in self.lists():
                gallery = isinstance(view, Gtk.FlowBox)
                view.set_selection_mode(Gtk.SelectionMode.MULTIPLE if active else Gtk.SelectionMode.NONE)
                if gallery:
                    view.heading.set_sensitive(not active)
                    view.heading.set_active(active or view.location not in self.owner.dashboard.collapsed)
                    if view.more:
                        view.more.set_sensitive(not active)
                view.unselect_all()
                for row in view:
                    if row.record["id"] in self.selected:
                        if gallery:
                            view.select_child(row)
                        else:
                            view.select_row(row)
                    if not gallery:
                        row.set_activatable(not active)
                    row.edit.set_visible(not active)
                    if row.suggestion:
                        row.suggestion.set_sensitive(not active)
                    row.arrow.set_visible(not active)
        finally:
            self.restoring = False
        self.selection_changed()

    def selection_changed(self, *_):
        if self.restoring or not self.toggle.get_active():
            return
        selected = self.selected.copy()
        for row in (item for view in self.lists() for item in view):
            key = row.record["id"]
            if row.is_selected():
                selected[key] = row.record["careActions"]
            else:
                selected.pop(key, None)
        if len(selected) > 50:
            self.restore_page()
            self.owner.status.set_text(self.labels["batchPlantLimit"])
            return
        if self.owner.status.get_text() == self.labels["batchPlantLimit"]:
            self.owner.status.set_text("")
        self.selected = selected
        self.count.set_text(f'{self.labels["selectedPlants"]} · {len(selected)} / 50')
        self.operations.set_sensitive(bool(selected))
        for button in self.care:
            allowed = bool(selected) and all(button.care_key in actions for actions in selected.values())
            button.set_visible(allowed)
        self.care.set_visible(any(button.get_visible() for button in self.care))

    def open_dialog(self, button, kind):
        if (not self.selected or self.owner.pending or not button.get_visible()
                or self.owner.dashboard.last != self.owner.dashboard.criteria()):
            return
        selection = list(self.selected)
        if kind in ("wateringPlain", "wateringWithFertilizer", "maintenance"):
            self.dialog = WorkspaceWindow(self.owner, kind, self.owner.parents[0][1], selection)
        else:
            self.dialog = BatchDialog(self.owner, selection, kind, button.get_label())
        self.dialog.present()


class BatchDialog(Gtk.Window):
    def __init__(self, owner, selection, kind, title):
        from schedule import ReminderFields, StageFields

        super().__init__(transient_for=owner, title=title, modal=True, destroy_with_parent=True,
                         default_width=390, resizable=False)
        self.owner = owner
        self.kind = kind
        self.selection = selection
        labels = owner.labels
        self.pending = None
        self.connect("close-request", lambda *_: bool(self.pending))
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16, margin_end=16,
                      margin_top=16, margin_bottom=16)
        self.set_child(box)
        box.append(Gtk.Label(label=f'{labels["batchConfirm"]} ({len(selection)})', xalign=0,
                             wrap=True, css_classes=["heading"]))
        if kind == "move":
            self.room = Gtk.Entry(placeholder_text=labels["room"])
            self.zone = Gtk.Entry(placeholder_text=labels["zone"])
            for field in (self.room, self.zone):
                field.update_property([Gtk.AccessibleProperty.LABEL], [field.get_placeholder_text()])
                box.append(field)
            box.append(Gtk.Label(label=labels["toSite"], xalign=0, wrap=True))
        elif kind == "stage":
            self.fields = StageFields(labels, owner.stage_options)
            self.fields.stage.connect("notify::selected", lambda picker, _: self.save.set_sensitive(picker.get_selected() > 0))
            box.append(self.fields)
            box.append(Gtk.Label(label=labels["batchStageHint"], xalign=0, wrap=True))
        else:
            self.fields = ReminderFields(labels, self.submit)
            box.append(self.fields)
        self.status = Gtk.Label(xalign=0, wrap=True, visible=False, css_classes=["error"])
        box.append(self.status)
        actions = Gtk.Box(spacing=8, halign=Gtk.Align.END)
        cancel = Gtk.Button(label=labels["cancel"])
        cancel.connect("clicked", lambda _: self.close())
        actions.append(cancel)
        self.save = Gtk.Button(label=title, sensitive=kind != "stage", css_classes=["suggested-action"])
        self.save.connect("clicked", self.submit)
        actions.append(self.save)
        box.append(actions)

    def submit(self, *_):
        if self.pending or self.owner.closed:
            return
        request = dict(operation="batchPlants", siteId=self.owner.dashboard.site, plantIds=self.selection, kind=self.kind)
        if self.kind == "move":
            request.update(room=self.room.get_text(), zone=self.zone.get_text())
        elif self.kind == "stage":
            try:
                stage, due, label = self.fields.values()
            except ValueError as error:
                self.status.set_text(str(error))
                self.status.set_visible(True)
                return
            request.update(stage=stage, dueAt=due, label=label)
        else:
            try:
                request.update(label=self.fields.name.get_text(), dueAt=self.fields.due())
            except ValueError:
                self.status.set_text(self.owner.labels["invalidDueTime"])
                self.status.set_visible(True)
                return
        self.save.grab_focus()
        self.pending = threading.Event()
        self.set_sensitive(False)
        future = self.owner.worker.submit(self.owner.engine.execute, request, self.pending)
        future.add_done_callback(lambda job: GLib.idle_add(self.finish, job))

    def finish(self, future):
        self.pending = None
        if self.owner.closed:
            return False
        try:
            error = future.result().get("error")
        except (OSError, ValueError):
            error = "storageUnavailable"
        if error:
            self.status.set_text(self.owner.labels.get(error, self.owner.labels["storageUnavailable"]))
            self.status.set_visible(True)
            self.set_sensitive(True)
        else:
            self.close()
            self.owner.alerts.refresh()
            self.owner.run(self.owner.page)
        return False

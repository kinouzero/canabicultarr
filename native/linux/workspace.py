"""Reusable GTK navigation and forms for local and connected management workspaces."""

import base64
import re
import threading
from datetime import date, datetime, time, timedelta
from itertools import groupby

import cairo
from gi.repository import Gdk, Gio, GLib, Graphene, Gtk, Pango

from appearance import with_icon
from cards import caption, card_heading, cover, icon, stage_summary, strain_summary
from display_locale import display_date, display_number, weekday
from connection import read_attachment, save_copy
from file_explorer import preview_document
from image_tools import memory_thumbnail, texture
from overview_pdf import render_pdf
from inventory import HISTORIES, workspace_stock_row


EQUIPMENT_SCREENS = {
    "assignSite", "assignRoom", "assignZone", "assignPlant", "detachRoom", "detachZone", "detachPlant",
    "enableEquipment", "disableEquipment",
}
EQUIPMENT_LIMIT = 50

SELECTION_PREFIXES = {
    "serverMoveBatch": "plant_", "serverCareBatch": "plant_", "serverActionBatch": "plant_",
    "serverWaterBatch": "plant_", "serverStrainBatch": "strain_",
}


def workspace_url(origin, path):
    if not isinstance(path, str) or not re.fullmatch(r"(?:/[a-z-]+)+(?:/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})?", path):
        return None
    if not isinstance(origin, str):
        return None
    match = re.fullmatch(r"https://(?:[a-zA-Z0-9._-]+|\[[0-9a-fA-F:]+\])(?::([0-9]{1,5}))?/?", origin)
    if not match or not 1 <= int(match[1] or "443") <= 65535:
        return None
    return origin.rstrip("/") + path


def route(screen, target):
    request = dict(operation="workspace", screen=screen, id=target, page=1, search="")
    if screen == "dailyActivity":
        size = {"7": 7, "30": 30}[target.rsplit(":", 1)[1]]
        request.update(activity_dates(size))
    return request


def activity_dates(size):
    first = date.today() - timedelta(days=size - 1)
    return {
        "firstDay": first.isoformat(),
        "dayStarts": [
            round(datetime.combine(first + timedelta(days=i), time.min).timestamp() * 1000)
            for i in range(size + 1)
        ],
    }


def export_report(engine, request, cancelled, labels):
    return render_export(engine.execute(request, cancelled), labels, cancelled)


def render_export(result, labels, cancelled):
    if result.get("status") != 200 or not result.get("overviewPdf"):
        return result
    report = result["overviewPdf"]
    try:
        data = render_pdf(report, labels, cancelled)
    except (OSError, ValueError, GLib.Error, cairo.Error):
        return {"error": "pdfUnavailable"}
    return {"status": 200, "copy": {"name": report["filename"], "content": base64.b64encode(data)}}


class SegmentBar(Gtk.Widget):
    COLORS = ("#7271d8", "#299569", "#d08026", "#3684d4", "#ce5588", "#229da6", "#9855bf", "#a67450")

    def __init__(self, counts, peak=None):
        super().__init__(height_request=8, hexpand=True, accessible_role=Gtk.AccessibleRole.PRESENTATION)
        self.counts = counts
        self.total = sum(counts) if peak is None else peak

    def do_snapshot(self, snapshot):
        left = count = 0
        if not self.total:
            return
        for index, value in enumerate(self.counts):
            if not value:
                continue
            count += value
            right = round(self.get_width() * count / self.total)
            color = Gdk.RGBA()
            color.parse(self.COLORS[index % len(self.COLORS)])
            snapshot.append_color(color, Graphene.Rect().init(left, 0, right - left, self.get_height()))
            left = right


class ReadingTrend(Gtk.Widget):
    def __init__(self, samples):
        # The adjacent labels expose the range and values to assistive technology.
        super().__init__(height_request=56, hexpand=True, accessible_role=Gtk.AccessibleRole.PRESENTATION,
                         css_classes=["accent"])
        self.samples = samples

    def do_snapshot(self, snapshot):
        step = self.get_width() / len(self.samples)
        width = min(step * 0.75, 20)
        color = self.get_style_context().get_color()
        for index, value in enumerate(self.samples):
            if value is not None:
                height = max(2, self.get_height() * value)
                left = (index + 0.5) * step - width / 2
                snapshot.append_color(color, Graphene.Rect().init(left, self.get_height() - height, width, height))


class OverviewSections(Gtk.Box):
    def __init__(self, field, value, labels):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.defaults = [opt["value"] for opt in field["options"]]
        self.lines = {}
        self.reset = Gtk.Button(label=labels["restoreDefaults"], halign=Gtk.Align.START)
        self.reset.connect("clicked", self.restore)
        self.append(self.reset)
        for option in field["options"]:
            key = option["value"]
            name = labels[option["label"]]
            line = Gtk.Box(spacing=8)
            toggle = Gtk.Switch(valign=Gtk.Align.CENTER)
            toggle.update_property([Gtk.AccessibleProperty.LABEL], [name])
            title = Gtk.Label(label=name, wrap=True, xalign=0, hexpand=True)
            title.set_mnemonic_widget(toggle)
            line.append(toggle)
            line.append(title)
            up = self.arrow(labels["moveUp"], name, key, -1)
            down = self.arrow(labels["moveDown"], name, key, 1)
            line.append(up)
            line.append(down)
            self.lines[key] = (line, toggle, up, down)
            self.append(line)
        self.apply(value.split(","))

    def arrow(self, action, name, key, step):
        icon = "go-up-symbolic" if step < 0 else "go-down-symbolic"
        button = Gtk.Button(icon_name=icon, tooltip_text=action)
        button.update_property([Gtk.AccessibleProperty.LABEL], [f"{action} · {name}"])
        button.connect("clicked", self.move, key, step)
        return button

    def apply(self, items):
        self.order = [key.removeprefix("-") for key in items]
        for key, item in zip(self.order, items):
            self.lines[key][1].set_active(key == item)
        self.refresh()

    def refresh(self):
        previous = self.reset
        for index, key in enumerate(self.order):
            line, _, up, down = self.lines[key]
            self.reorder_child_after(line, previous)
            previous = line
            up.set_sensitive(index > 0)
            down.set_sensitive(index < len(self.order) - 1)

    def move(self, button, key, step):
        index = self.order.index(key)
        target = index + step
        if 0 <= target < len(self.order):
            self.order[index], self.order[target] = self.order[target], key
            self.refresh()
            (button if button.get_sensitive() else self.lines[key][1]).grab_focus()

    def restore(self, *_):
        self.apply(self.defaults)

    def value(self):
        return ",".join(key if self.lines[key][1].get_active() else "-" + key for key in self.order)


class WorkspacePhoto(Gtk.Box):
    """Keep the original bytes and preview in this editor only."""

    def __init__(self, window, title):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.window = window
        self.data = None
        self.preview = Gtk.Picture(visible=False, can_shrink=True, alternative_text=window.labels["photo"])
        self.append(self.preview)
        self.append(Gtk.Label(label=window.labels["serverPhotoHint"], wrap=True, xalign=0))
        buttons = Gtk.Box(spacing=8)
        self.choose = Gtk.Button(label=title)
        self.choose.connect("clicked", lambda _: window.connection.pick_image("serverChoosePhoto", self.read, parent=window))
        buttons.append(self.choose)
        self.remove_button = Gtk.Button(label=window.labels["remove"], visible=False)
        self.remove_button.connect("clicked", self.clear)
        buttons.append(self.remove_button)
        self.append(buttons)

    def clear(self, *_):
        self.data = None
        self.preview.set_paintable(None)
        self.preview.set_visible(False)
        self.remove_button.set_visible(False)
        self.window.status.set_visible(False)
        self.window.update_actions()

    def read(self, path):
        window = self.window
        if window.pending or window.closed or window.owner.closed:
            return

        def decode():
            data = read_attachment(path)
            return data, memory_thumbnail(data, (480, 320), max_pixels=16_000_000) if data else None

        window.pending = threading.Event()
        window.spinner.start()
        window.back.set_sensitive(False)
        self.set_sensitive(False)
        self.clear()
        job = window.owner.worker.submit(decode)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, priority=GLib.PRIORITY_DEFAULT))

    def finish(self, future):
        window = self.window
        if window.closed or window.owner.closed:
            return GLib.SOURCE_REMOVE
        window.pending = None
        window.spinner.stop()
        window.back.set_sensitive(True)
        self.set_sensitive(True)
        try:
            data, frame = future.result()
        except (OSError, ValueError):
            data, frame = None, None
        if frame:
            self.data = data
            self.preview.set_paintable(texture(frame))
            self.preview.set_visible(True)
            self.remove_button.set_visible(True)
        else:
            window.status.set_text(window.labels["serverPhotoHint"])
            window.status.set_visible(True)
        window.update_actions()
        return GLib.SOURCE_REMOVE


LOCAL_PREVIEW_SCREENS = {"entryReview", "locations", "room", "zone", "locationCovers", "locationCover"}


class WorkspaceWindow(Gtk.Window):
    def __init__(self, owner, screen, target, plant_ids=None, *, on_saved=None, connection=None):
        super().__init__(transient_for=connection or owner, modal=True, destroy_with_parent=True,
                         default_width=560, default_height=620,
                         title=owner.labels["connectedWorkspace" if connection else "workspace"])
        self.owner = owner
        self.worker = owner.worker
        self.connection = connection
        self.on_saved = on_saved
        self.labels = owner.labels
        self.stage_names = {}
        self.stage_icons = {}
        self.pending = None
        self.closed = self.saving = False
        self.chooser = None
        self.server_report = None
        self.history = []
        self.draft = {}
        self.current = route(screen, target)
        self.saved = False
        self.removed_plant = None
        if plant_ids:
            self.current["plantIds"] = plant_ids
        self.fields = {}
        self.connect("close-request", self.close_request)

        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16,
                       margin_end=16, margin_top=16, margin_bottom=16)
        self.set_child(root)
        header = Gtk.Box(spacing=10)
        self.back = Gtk.Button(icon_name="go-previous-symbolic", tooltip_text=self.labels["back"], visible=False)
        self.back.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["back"]])
        self.back.connect("clicked", self.go_back)
        header.append(self.back)
        heading = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True)
        self.heading = Gtk.Label(xalign=0, css_classes=["title-2"], ellipsize=Pango.EllipsizeMode.END)
        self.subject = Gtk.Label(xalign=0, css_classes=["dim-label"], ellipsize=Pango.EllipsizeMode.END)
        heading.append(self.heading)
        heading.append(self.subject)
        header.append(heading)
        self.export = Gtk.Button(label=self.labels["exportCsv"], visible=False, valign=Gtk.Align.CENTER)
        self.export.connect("clicked", lambda _: self.load(self.current, export=True))
        header.append(self.export)
        self.export_menu = Gtk.MenuButton(visible=False, valign=Gtk.Align.CENTER)
        header.append(self.export_menu)
        self.spinner = Gtk.Spinner()
        header.append(self.spinner)
        root.append(header)
        self.search = Gtk.SearchEntry(placeholder_text=self.labels["searchWorkspace"], visible=False)
        self.search.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["searchWorkspace"]])
        self.search.connect("notify::text", self.search_edited)
        self.search.connect("search-changed", self.search_changed)
        self.search.connect("activate", self.search_changed)
        root.append(self.search)
        self.equipment = set()
        self.syncing_equipment = False
        self.equipment_bar = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, visible=False)
        self.equipment_count = Gtk.Label(xalign=0, wrap=True, css_classes=["heading"])
        self.equipment_bar.append(self.equipment_count)
        buttons = Gtk.Box(spacing=8)
        self.equipment_page = Gtk.CheckButton(label=self.labels["selectPage"], hexpand=True)
        self.equipment_page.connect("toggled", self.toggle_equipment_page)
        self.equipment_clear = Gtk.Button(label=self.labels["clearEquipmentSelection"])
        self.equipment_clear.connect("clicked", lambda _: self.set_equipment(set()))
        buttons.append(self.equipment_page)
        buttons.append(self.equipment_clear)
        self.equipment_bar.append(buttons)
        root.append(self.equipment_bar)

        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_end=6)
        self.rows = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE,
                                show_separators=True)
        self.rows.connect("row-activated", self.open_row)
        body.append(self.rows)
        self.empty = Gtk.Label(label=self.labels["emptyWorkspace"], wrap=True, visible=False,
                               css_classes=["dim-label"])
        self.empty_line = Gtk.Box(spacing=12, visible=False)
        self.empty_icon = icon("inventory", 24)
        self.empty_line.append(self.empty_icon)
        self.empty_line.append(self.empty)
        body.append(self.empty_line)
        self.form = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        body.append(self.form)
        self.scroll = Gtk.ScrolledWindow(child=body, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        root.append(self.scroll)
        self.status = Gtk.Label(wrap=True, xalign=0, visible=False, css_classes=["error"])
        root.append(self.status)
        self.retry = Gtk.Button(label=self.labels["retry"], visible=False)
        self.retry.connect("clicked", lambda _: self.load(self.current))
        root.append(self.retry)
        self.pager = Gtk.Box(spacing=12, visible=False, halign=Gtk.Align.CENTER)
        self.previous = Gtk.Button(label=self.labels["previous"])
        self.next = Gtk.Button(label=self.labels["next"])
        self.page = Gtk.Label()
        for button, step in ((self.previous, -1), (self.next, 1)):
            button.connect("clicked", lambda _, delta=step: self.load(self.current | {"page": self.current["page"] + delta}))
        self.pager.append(self.previous)
        self.pager.append(self.page)
        self.pager.append(self.next)
        root.append(self.pager)
        self.save = Gtk.Button(visible=False, css_classes=["suggested-action"], halign=Gtk.Align.END)
        self.save.connect("clicked", self.submit)
        root.append(self.save)
        self.web_path = None
        self.web = Gtk.Button(label=self.labels["serverOpenWeb"], visible=False, halign=Gtk.Align.END)
        self.web.connect("clicked", self.open_web)
        root.append(self.web)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self.shortcut)
        self.add_controller(keys)
        self.load(self.current)

    def web_url(self):
        state = self.connection.state if self.connection else None
        if not state or state.get("workspaceEnabled") is not True or state.get("error"):
            return None
        return workspace_url(state.get("origin"), self.web_path)

    def open_web(self, *_):
        url = self.web_url()
        if not url or self.closed or self.pending:
            return

        def failed():
            if not self.closed and not self.pending and self.web_url() == url:
                self.status.set_text(self.labels["noBrowser"])
                self.status.set_visible(True)

        def opened(_, result):
            try:
                if not Gio.AppInfo.launch_default_for_uri_finish(result):
                    failed()
            except GLib.Error:
                failed()

        self.status.set_visible(False)
        try:
            Gio.AppInfo.launch_default_for_uri_async(url, None, None, opened)
        except GLib.Error:
            failed()

    def shortcut(self, _, key, code, state):
        if key == Gdk.KEY_Escape:
            self.close()
            return True
        if key == Gdk.KEY_Left and state & Gdk.ModifierType.ALT_MASK:
            self.go_back()
            return True
        return False

    def close_request(self, *_):
        if self.saving:
            return True
        self.closed = True
        if self.chooser:
            self.chooser.destroy()
        if self.pending:
            self.pending.set()
        if not self.owner.closed:
            if self.connection:
                if self.saved:
                    self.connection.run(self.connection.account.request, "refresh")
            elif self.on_saved:
                if self.saved:
                    self.on_saved()
            elif self.saved or "plantIds" not in self.current:
                self.owner.alerts.refresh()
                if self.removed_plant:
                    self.owner.plant_removed(self.removed_plant)
                else:
                    self.owner.run(1 if self.owner.stock_item else self.owner.page, refresh_context=True)
        return False

    def go_back(self, *_):
        if self.history and not self.pending:
            parent, self.draft = self.history.pop()
            self.load(parent)

    def open_row(self, _, row):
        if self.pending or not row.get_activatable() or self.search_changed():
            return
        if row.record["screen"] == "entryFile":
            if self.connection is None and self.current["screen"] in LOCAL_PREVIEW_SCREENS:
                self.load(self.current, entry_file=row.record["id"])
            return
        if row.record["screen"] in ("sitePhotos", "roomPhotos", "zonePhotos"):
            self.owner.open_gallery(self, row.record["screen"], row.record["id"], self.subject.get_text())
            return
        prefix = self.selection_prefix()
        changes = {key: value for key, (field, editor) in self.fields.items()
                   if not (prefix and key.startswith(prefix)) and (value := self.field_value(field, editor)) != field["value"]}
        self.history.append((self.current, {} if self.selecting_equipment() else changes))
        self.draft = {}
        if self.current["screen"] == "findWateringProduct" and len(self.history) >= 2:
            self.draft["dose"] = self.history[-2][1].get("dose", "")
        self.load(route(row.record["screen"], row.record["id"]))

    def selecting_equipment(self):
        return self.connection is None and self.current["screen"] in EQUIPMENT_SCREENS

    def toggle_equipment_page(self, button):
        if not self.syncing_equipment:
            self.toggle_equipment(button, None, set(self.fields) - {"confirm"})

    def toggle_equipment(self, editor, _prop, visible):
        if self.syncing_equipment:
            return
        if editor.get_active():
            devices = {key.partition(":")[0] for key in visible}
            previous = {key for key in self.equipment if key.partition(":")[0] not in devices}
            self.set_equipment(previous | visible)
        else:
            self.set_equipment(self.equipment - visible)

    def set_equipment(self, keys):
        over_limit = len(keys) > EQUIPMENT_LIMIT
        if not over_limit:
            self.equipment = keys
        self.syncing_equipment = True
        for key, (_, editor) in self.fields.items():
            editor.set_active(key in self.equipment)
        self.syncing_equipment = False
        self.status.set_text(self.labels["equipmentSelectionLimit"] if over_limit else "")
        self.status.set_visible(over_limit)
        self.update_actions()

    def update_equipment_bar(self, ready):
        visible = set(self.fields) - {"confirm"}
        hidden = len(self.equipment - visible)
        count = f'{self.labels["selectedEquipment"]} · {len(self.equipment)} / {EQUIPMENT_LIMIT}'
        if hidden:
            count += f'   ·   {self.labels["equipmentHiddenSelection"]} · {hidden}'
        self.equipment_count.set_text(count)
        self.syncing_equipment = True
        self.equipment_page.set_active(bool(visible) and visible <= self.equipment)
        self.equipment_page.set_inconsistent(bool(visible & self.equipment) and not visible <= self.equipment)
        self.syncing_equipment = False
        self.equipment_page.set_sensitive(ready and bool(visible))
        self.equipment_clear.set_sensitive(ready and bool(self.equipment))

    def selection_prefix(self):
        if self.connection is None:
            return None
        screen = self.current["screen"]
        if not self.current["id"] and screen in ("guestMove", "guestTransition", "guestWater", "guestFertilize", "guestMaintain"):
            return "plant_"
        return SELECTION_PREFIXES.get(screen)

    def selection_count(self):
        prefix = self.selection_prefix()
        if not prefix:
            return 0
        return sum(editor.get_active() for key, (_, editor) in self.fields.items() if key.startswith(prefix))

    def selection_ready(self, selected):
        if self.current["screen"] == "serverUploadImage":
            return "photo" in self.fields and bool(self.fields["photo"][1].data)
        for key, (field, editor) in self.fields.items():
            if key == "previous" and field["required"] and not self.field_value(field, editor):
                return False
            if key == "confirm" or key.startswith("review_"):
                if field["kind"] != "toggle" or not editor.get_active():
                    return False
        if self.selecting_equipment():
            return bool(set(self.fields) - {"confirm"}) and 0 < len(self.equipment) <= EQUIPMENT_LIMIT
        prefix = self.selection_prefix()
        if not prefix:
            return True
        if prefix == "strain_":
            return 0 < selected <= 100 and any(
                self.field_value(field, editor).strip()
                for key, (field, editor) in self.fields.items() if not key.startswith(prefix)
            )
        return selected > 0

    def update_actions(self, *_):
        ready = not self.pending and self.search.get_text() == self.current["search"]
        self.export.set_sensitive(ready)
        self.export_menu.set_sensitive(ready)
        self.pager.set_sensitive(ready)
        if self.selecting_equipment():
            self.update_equipment_bar(ready)
        selected = self.selection_count() if ready else 0
        if self.selection_prefix() == "strain_":
            self.save.set_label(f'{self.labels["editStrains"]} ({selected})')
        self.save.set_sensitive(ready and self.selection_ready(selected))

    def search_edited(self, *_):
        # The editable changes before Gtk.SearchEntry emits its debounced search-changed.
        prefix = self.selection_prefix()
        if (prefix or self.selecting_equipment()) and not self.pending and self.search.get_text() != self.current["search"]:
            for key, (_, editor) in self.fields.items():
                if key == "confirm" or (prefix and key.startswith(prefix)):
                    editor.set_active(False)
        self.update_actions()

    def search_changed(self, *_):
        if (self.pending or not self.search.get_visible()
                or self.current["search"] == self.search.get_text()):
            return False
        self.load(self.current | {"page": 1, "search": self.search.get_text()})
        return True

    def configure_export(self, panel):
        screen = self.current["screen"]
        if self.connection:
            if (not panel["canExport"] or not panel.get("reportAsOf")
                    or screen not in ("serverFile", "serverTrendDay", "serverTrendWeek", "serverTrendMonth",
                                      "serverOverviewWeek", "serverOverviewMonth", "guestOverview", "guestReadings", "guestReadingReport")):
                self.export.set_visible(False)
                self.export_menu.set_visible(False)
                return
            self.server_report = route(screen, self.current["id"]) | {
                "reportAsOf": panel["reportAsOf"], "reportLocale": self.owner.language,
            }
        formats = ((self.connection is not None and screen != "serverFile")
                   or screen in ("overview", "readings", "readingReport"))
        self.export.set_label(self.labels["export" if screen == "serverFile" else "exportCsv"])
        self.export.set_visible(panel["canExport"] and not formats)
        self.export_menu.set_visible(panel["canExport"] and formats)
        if not self.export_menu.get_visible():
            return
        self.export_menu.set_label(self.labels["exportReportMenu"])
        activity = screen == "overview" and any(row["screen"] == "sitePeriods" for row in panel["rows"])
        items = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
        for period in ((7, 30) if activity else (None,)):
            suffix = " · " + self.labels[f"stockLast{period}"] if period else ""
            for label, file_type in (("exportCsv", "csv"), ("exportPdf", "pdf")):
                item = Gtk.Button(label=self.labels[label] + suffix, css_classes=["flat"])
                item.connect("clicked", self.choose_export, file_type, period)
                items.append(item)
        self.export_menu.set_popover(Gtk.Popover(child=items))

    def choose_export(self, _, file_type, period):
        self.export_menu.popdown()
        self.load(self.current, export=True, file_type=file_type, period=period)

    def load(self, target, values=None, export=False, file_type="", period=None, entry_file=None):
        if self.pending or self.closed:
            return
        if entry_file is not None and (self.connection is not None or target["screen"] not in LOCAL_PREVIEW_SCREENS):
            return
        if self.connection and export:
            if not self.server_report or self.server_report["screen"] != target["screen"]:
                return
            if target["screen"] == "serverFile":
                file_type = "file"
            elif file_type not in ("csv", "pdf"):
                return
        prefix = self.selection_prefix()
        if prefix and target["screen"] == self.current["screen"] and values is None and self.fields:
            # A filter may briefly yield no results. Keep only the shared input across pages.
            self.draft = {key: self.field_value(field, editor) for key, (field, editor) in self.fields.items()
                          if not key.startswith(prefix) and key != "confirm"}
        if target["screen"] != self.current["screen"] or target["id"] != self.current["id"]:
            self.equipment.clear()
        self.equipment_bar.set_sensitive(False)
        self.saving = values is not None
        self.pending = threading.Event()
        self.status.set_visible(False)
        self.status.add_css_class("error")
        self.retry.set_visible(False)
        self.spinner.start()
        self.current = target
        for widget in (self.back, self.scroll, self.save, self.web, self.pager):
            widget.set_sensitive(False)
        self.search.set_sensitive(not self.saving and not export)
        if entry_file is not None:
            target = {"operation": "openDocument", "id": entry_file}
        elif export:
            self.export.set_sensitive(False)
            self.export_menu.set_sensitive(False)
            if self.connection:
                target = self.server_report | {"exportFormat": file_type}
            else:
                target = {key: target[key] for key in ("screen", "id", "search", "firstDay", "dayStarts") if key in target}
                target.update(operation="exportReport", format=file_type)
                if period:
                    target.update(activity_dates(period))
        elif self.saving:
            self.archiving = bool(target["id"]) and (
                (target["screen"] == "guestTransition" and values.get("stage") == "archived")
                or (target["screen"] == "guestApplyPath" and any(
                    row.record["label"] == "nextStageTarget" and row.record["badge"] == "archived" for row in self.rows
                ))
            )
            target = target | {"save": True, "values": values}
        else:
            self.server_report = None
            self.export.set_visible(False)
            self.export_menu.set_visible(False)
            self.save.set_visible(False)
            self.web_path = None
            self.web.set_visible(False)
            self.pager.set_visible(False)
            self.back.set_visible(bool(self.history))
            if self.search.get_text() != target["search"]:
                self.search.set_text(target["search"])
        if self.connection:
            if export and target.get("reportAsOf") == "refresh":
                account, labels, cancel = self.connection.account, self.labels, self.pending
                job = self.owner.worker.submit(lambda: render_export(account.workspace(target), labels, cancel))
            elif self.saving and target["screen"] == "serverUploadImage":
                job = self.owner.worker.submit(self.connection.account.workspace, target, photo=self.fields["photo"][1].data)
            else:
                job = self.owner.worker.submit(self.connection.account.workspace, target)
        elif export:
            job = self.owner.worker.submit(export_report, self.owner.engine, target, self.pending, self.labels)
        else:
            job = self.owner.worker.submit(self.owner.engine.execute, target, self.pending)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, export, entry_file,
                                                          priority=GLib.PRIORITY_DEFAULT))

    def finish(self, future, export, entry_file=None):
        if self.closed or self.owner.closed:
            return GLib.SOURCE_REMOVE
        self.pending = None
        saved, self.saving = self.saving, False
        self.spinner.stop()
        self.equipment_bar.set_sensitive(True)
        for widget in (self.back, self.scroll, self.save, self.web, self.pager, self.search, self.export, self.export_menu):
            widget.set_sensitive(True)
        try:
            result = future.result()
        except (OSError, ValueError):
            result = {"error": "storageUnavailable"}
        if result.get("status") != 200 or result.get("error"):
            if self.connection and (result.get("status") in (401, 403, 419) or result.get("error") in (
                    "sessionExpired", "accessDenied", "pairAgain", "keychainError", "unlockFailed")):
                self.saved = False
                self.connection.invalidate(result.get("error") or "accessDenied")
                self.close()
                return GLib.SOURCE_REMOVE
            self.status.set_text(self.labels.get(result.get("error"), self.labels["storageUnavailable"]))
            self.status.set_visible(True)
            self.update_actions()
            if not saved and not export and entry_file is None:
                self.retry.set_visible(True)
                self.scroll.set_sensitive(False)
            return GLib.SOURCE_REMOVE
        if entry_file is not None:
            if not preview_document(self, result, entry_file):
                self.status.set_text(self.labels["fileUnavailable"])
                self.status.set_visible(True)
        elif export:
            documents = result.get("data") or []
            copy = result.get("copy") if not self.connection or self.server_report.get("reportAsOf") == "refresh" else None
            if not copy and len(documents) == 1:
                copy = documents[0].get("file")
            self.status.set_visible(True)
            if not copy:
                self.status.set_text(self.labels["fileUnavailable"])
                return GLib.SOURCE_REMOVE
            self.status.remove_css_class("error")
            self.status.set_text(self.labels["exportHint"])
            save_copy(self, self.status, copy)
        elif saved:
            self.equipment.clear()
            self.saved = True
            if "plantIds" in self.current:
                self.close()
                return GLib.SOURCE_REMOVE
            if not self.connection:
                if self.current["screen"] == "removeLocalPlant" and self.current["id"]:
                    self.removed_plant = self.current["id"].partition(":")[0]
                    self.close()
                    return GLib.SOURCE_REMOVE
                self.owner.alerts.refresh()
            if self.current["screen"] in ("serverAddThreshold", "serverAddMissing"):
                for index in reversed(range(len(self.history))):
                    if self.history[index][0]["screen"] == "serverRules":
                        del self.history[index + 1:]
                        break
            if (self.current["screen"] == "serverDeleteFolder" and self.history
                    and self.history[-1][0]["screen"] == "serverFolders"):
                # Folder ancestors use the same screen. Only leave the removed folder.
                self.history.pop()
                if not self.history:
                    self.close()
                    return GLib.SOURCE_REMOVE
            # A stage or strain can disappear from its report when the last plant is archived.
            archived = ("guestPlant", "guestStagePlants", "guestStrainPlants") if self.archiving else ()
            pickers = {
                "entryAttach": ("entryLibrary",),
                "locationCover": ("locationCovers",),
                "newChannel": ("channelTypes",),
                "guestNewChannel": ("guestChannelTypes",),
                "guestRemovePoint": ("guestRestore",),
                "guestRemovePlant": ("guestPlant", "guestStagePlants", "guestStrainPlants"),
                "guestArchiveStrain": ("guestEditStrain",),
                "guestRestoreStrain": ("guestEditStrain",),
                "guestOfflineMerge": ("guestOfflineChange",),
                "guestOfflineRetry": ("guestOfflineChange",),
                "guestOfflineDiscard": ("guestOfflineChange",),
                "serverOfflineMerge": ("serverOfflineChange",),
                "serverOfflineRetry": ("serverOfflineChange",),
                "serverOfflineDiscard": ("serverOfflineChange",),
                "serverEditReminder": ("serverReminder",),
                "serverCompleteReminder": ("serverReminder",),
                "serverRemoveReminder": ("serverReminder",),
                "serverNewPeriod": ("serverPeriodPicker",),
                "serverPeriodDose": ("serverPeriodPicker",),
                "serverRemovePeriod": ("serverPeriodProducts",),
                "serverEditTransition": ("serverTransitionTargets",),
                "serverInsertStage": ("serverTransitionTargets",),
                "serverStageDestination": ("serverStagePlaces",),
                "serverMoveFolder": ("serverFolderPicker",),
                "guestTransition": archived,
                "guestApplyPath": ("guestTransition", *archived),
                "serverMoveFile": ("serverFileDestinations",),
                "serverMovePlant": ("serverPlantPlaces",),
                "serverAttachLocation": ("serverChooseDeviceLocation",),
                "serverAttachPlantDevice": ("serverChoosePlantDevice",),
                "serverEditPlantChannel": ("serverChoosePlantChannel",),
                "serverEditLocationChannel": ("serverChooseLocationChannel",),
                "serverDeletePlant": ("serverPlant",),
                "serverDeleteLocation": ("serverLocation",),
                "serverRemoveSource": ("serverSource",),
                "serverPairBluetooth": ("serverBluetoothResult",),
                "serverReadBluetooth": ("serverBluetoothDevice",),
                "serverUnpairBluetooth": ("serverBluetoothDevice",),
                "serverActionBatch": ("serverChooseBatchAction",),
                "serverRecordStage": ("serverPlantActions", "serverTemplatePicker"),
                "serverWeighPlant": ("serverPlantActions", "serverTemplatePicker"),
                "serverWaterPlant": ("serverPlantActions", "serverTemplatePicker"),
                "serverFertilizePlant": ("serverPlantActions", "serverTemplatePicker"),
                "serverMaintainPlant": ("serverPlantActions", "serverTemplatePicker"),
                "serverAddDevice": ("serverChooseDevicePlace",),
                "serverPowerSettings": ("serverChooseControl",),
                "serverPumpSettings": ("serverChooseControl",),
                "serverReceiveStock": ("serverChooseStockLocation",),
                "serverIssueStock": ("serverChooseStockLocation",),
                "serverTransferStock": ("serverChooseStockLocation",),
                "serverCountStock": ("serverChooseStockLocation",),
                "serverChangeStrain": ("serverPlantStrains",),
                "serverChangePot": ("serverPlantPots",),
                "changePot": ("plantPots",),
                "serverLinkSeedStock": ("serverSeedStocks",),
                "serverLinkStrainImage": ("serverStrainImages",),
                "serverLinkRecordImage": ("serverRecordImages",),
                "serverSetCover": ("serverChooseCover",),
                "serverAttachEventFile": ("serverEventFiles",),
                "serverUploadImage": ("serverStrainImages", "serverRecordImages"),
            }.get(self.current["screen"])
            if pickers:
                while self.history and self.history[-1][0]["screen"] in pickers:
                    self.history.pop()
                if not self.history:
                    self.close()
                    return GLib.SOURCE_REMOVE
            from_cycle = self.current["screen"] == "repot" and self.history and self.history[-1][0]["screen"] == "lifecycle"
            if (self.current["screen"] == "retireCareType" and self.history
                    and self.history[-1][0]["screen"] == "mergeCareType"):
                self.history.pop()
            if from_cycle or self.current["screen"] in ("applyStagePath", "deleteStagePath", "deleteStage", "retireCareType",
                                                        "deleteTemplate", "deleteEventType", "deleteMeasureType"):
                # The previous editor no longer applies.
                if self.history:
                    self.history.pop()
                if not self.history:
                    self.close()
                    return GLib.SOURCE_REMOVE
            if (self.current["screen"] == "newWateringProduct" and self.history
                    and self.history[-1][0]["screen"] == "findWateringProduct"):
                # Skip both the search and the empty chooser once the product is attached.
                del self.history[-2:]
            if self.history:
                self.go_back()
            else:
                self.draft = {}
                if self.selection_prefix():
                    self.fields.clear()
                self.load(self.current)
        elif not self.search_changed():
            self.render(result["panel"], result["hasNext"])
        return GLib.SOURCE_REMOVE

    def label(self, key):
        return with_icon(self.stage_icons.get(key), self.stage_names.get(key) or self.labels.get(key, key), self)

    def render(self, panel, more):
        self.stage_names = panel.get("stageNames", {})
        self.stage_icons = panel.get("stageIcons", {})
        self.heading.set_text(self.label(panel["title"]))
        self.heading.set_tooltip_text(self.heading.get_text())
        self.subject.set_text(panel["subject"])
        self.subject.set_tooltip_text(panel["subject"])
        self.subject.set_visible(bool(panel["subject"]))
        self.search.set_visible(panel["searchable"])
        self.configure_export(panel)
        while row := self.rows.get_first_child():
            self.rows.remove(row)
        # Both sessions open serverHome, but Desktop returns the guestHome panel.
        screen = self.current["screen"]
        guest = screen.startswith("guest") or (screen == "serverHome" and panel["title"] == "guestHome")
        prefix = "guest" if guest else "server"
        for target, group in groupby(panel["rows"], key=lambda record: record["screen"]):
            if screen in ("guestDashboard", "serverDashboardGroup") and target in ("guestPlant", "serverPlant", "serverChannel"):
                strip = Gtk.Box(spacing=12, margin_bottom=12)
                for record in group:
                    card = Gtk.ListBox(css_classes=["plant-card"], width_request=320, selection_mode=Gtk.SelectionMode.NONE)
                    card.connect("row-activated", self.open_row)
                    card.append(self.row(record, prefix, gallery=target != "serverChannel"))
                    strip.append(card)
                scroll = Gtk.ScrolledWindow(child=strip, vscrollbar_policy=Gtk.PolicyType.NEVER, hexpand=True)
                self.rows.append(Gtk.ListBoxRow(child=scroll, activatable=False, selectable=False))
            else:
                for record in group:
                    self.rows.append(self.row(record, prefix))
        self.rows.set_visible(bool(panel["rows"]))
        no_matches = panel["searchable"] and not any(
            row["name"] or row["detail"] or not row["screen"] for row in panel["rows"])
        stock = screen in HISTORIES or screen in ("stock", "stockLow", "stockPlaces", "places", "stockStrains",
                                                 "serverItems", "serverLowStock", "serverStockBalances")
        empty_key = "emptyMovements" if screen in HISTORIES else "emptyWorkspace"
        if screen in ("stock", "serverItems") and not self.current["search"]:
            empty_key = "emptyStock"
        self.empty.set_text(self.labels[empty_key])
        self.empty_icon.set_visible(stock)
        self.empty_line.set_css_classes(["stock-empty"] if stock else [])
        empty = not panel["fields"] and not panel["action"] and (not panel["rows"] or no_matches)
        self.empty.set_visible(empty)
        self.empty_line.set_visible(empty)
        while child := self.form.get_first_child():
            self.form.remove(child)
        self.fields.clear()
        for field in panel["fields"]:
            self.add_field(field)
        if screen in ("lifecycle", "guestTransition") and "harvestWeightGrams" in self.fields:
            field, stage = self.fields["stage"]
            weight = self.fields["harvestWeightGrams"][1]

            def show_weight(*_):
                needed = self.field_value(field, stage) == "maturation"
                weight.get_parent().set_visible(needed)
                if not needed:
                    weight.set_text("")

            stage.connect("notify::selected", show_weight)
            show_weight()
        self.equipment_bar.set_visible(self.selecting_equipment() and bool(self.fields or self.equipment))
        self.form.set_visible(bool(self.fields))
        self.save.set_visible(bool(panel["action"]))
        self.save.set_label(self.label(panel["action"]))
        self.web_path = None if guest else panel.get("webPath")
        self.web.set_visible(self.web_url() is not None)
        self.update_actions()
        destructive = self.current["screen"] == "removeLocalPlant" or panel["title"] in (
            "deleteStagePath", "deleteStage", "retireCareType", "confirmCareTypeMerge", "deleteTemplate",
            "deleteEventType", "deleteMeasureType", "purgeLocalReadings",
            "serverDeletePlant", "serverDeleteLocation", "serverDeleteFolder", "serverRemoveReminder", "serverRemoveSource",
            "serverRemoveStage", "serverRemoveTransition", "serverRemovePeriod", "serverRemoveDose",
            "guestRemovePoint", "offlineDiscard",
        )
        self.save.set_css_classes(["destructive-action" if destructive else "suggested-action"])
        page = self.current["page"]
        self.pager.set_visible(more or page > 1)
        self.page.set_text(str(page))
        self.previous.set_sensitive(page > 1)
        self.next.set_sensitive(more)
        self.scroll.get_vadjustment().set_value(0)

    def stage_summary(self, detail, slices):
        if not slices:
            detail.append(Gtk.Label(label=self.labels["noActivePlants"], xalign=0, wrap=True))
            return
        bar = SegmentBar([item["count"] for item in slices])
        detail.append(Gtk.Label(label=f'{self.labels["activePlants"]} · {bar.total:n}', xalign=0, wrap=True))
        detail.append(bar)
        self.legend(detail, [(self.label(item["stage"]), item["count"]) for item in slices], 2)

    def daily_summary(self, detail, day):
        values = [(self.labels[label], day[key]) for label, key in (
            ("activityWaterings", "waterings"), ("maintenance", "maintenance"), ("activityTransitions", "transitions")
        )]
        if day["day"]:
            day_date = date.fromisoformat(day["day"])
            stamp = f"{weekday(day_date, self.labels)} {display_date(day_date)}"
            detail.append(Gtk.Label(label=stamp, xalign=0, css_classes=["heading"]))
            if day["peak"]:
                detail.append(SegmentBar([count for _, count in values], day["peak"]))
        self.legend(detail, values, 3)

    @staticmethod
    def legend(detail, values, columns):
        legend = Gtk.Grid(column_homogeneous=True, column_spacing=10, row_spacing=4)
        for index, (name, count) in enumerate(values):
            color = SegmentBar.COLORS[index % len(SegmentBar.COLORS)]
            entry = Gtk.Box(spacing=6)
            dot = Gtk.Label(accessible_role=Gtk.AccessibleRole.PRESENTATION)
            dot.set_markup(f'<span foreground="{color}">●</span>')
            entry.append(dot)
            entry.append(Gtk.Label(label=f'{name} · {count:n}', xalign=0, wrap=True,
                                   wrap_mode=Pango.WrapMode.WORD_CHAR))
            legend.attach(entry, index % columns, index // columns, 1, 1)
        detail.append(legend)

    def record_card(self, row, line, record, frame, gallery):
        metadata = record["card"]
        if gallery:
            line.set_orientation(Gtk.Orientation.VERTICAL)
        line.append(cover(frame, compact=not gallery))
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5, hexpand=True)
        line.append(body)
        suffix = record["id"][-8:]
        repeated = record["detail"].endswith(" · " + suffix) or record["detail"] == suffix
        header = card_heading(record["name"], record["id"], " · " + suffix if repeated else "")
        if row.get_activatable():
            header.append(icon("chevronRight"))
        body.append(header)
        if strain := metadata.get("strain"):
            body.append(caption("strain", strain))
        if traits := metadata.get("traits"):
            body.append(caption("seed", " · ".join(self.label(key) for key in traits)))
        if record["screen"] == "serverPlant":
            if place := metadata.get("location"):
                body.append(caption("location", place))
            stage = metadata.get("stageName") or self.label(record["badge"])
            if stage:
                planned = record["badge"] == "planned"
                stage_summary(body, self.labels, stage, since=None if planned else metadata.get("since"),
                              day=None if planned else metadata.get("day"), due=metadata.get("due"),
                              watered=metadata.get("lastWatering"),
                              watering_due=metadata.get("wateringDue"))
        else:
            strain_summary(body, self.labels, metadata)
            if record["badge"]:
                body.append(caption("info", self.label(record["badge"])))
        return row

    def row(self, record, prefix, gallery=False):
        opens = record["screen"].startswith(prefix) if self.connection else bool(record["screen"])
        row = Gtk.ListBoxRow(activatable=opens, selectable=False)
        row.record = record
        if stock := workspace_stock_row(self.labels, self.current["screen"], record):
            if opens:
                stock.append(icon("chevronRight"))
            row.set_child(stock)
            return row
        line = Gtk.Box(spacing=8, margin_top=10, margin_bottom=10, margin_start=10, margin_end=10)
        row.set_child(line)
        frame = None
        thumbnail = record.get("thumbnail")
        if self.connection and thumbnail and len(thumbnail) <= 32768:
            try:
                frame = memory_thumbnail(base64.b64decode(thumbnail, validate=True), (160, 160), max_pixels=160 * 160)
            except ValueError:
                frame = None
        if self.connection and record.get("card") and record["screen"] in ("serverPlant", "serverStrain"):
            return self.record_card(row, line, record, frame, gallery)
        if gallery:
            line.set_orientation(Gtk.Orientation.VERTICAL)
            line.append(cover(frame))
        elif frame:
            line.append(Gtk.Image(paintable=texture(frame), pixel_size=64))
        if record["warning"]:
            late = record["screen"] == "plant" and record["at"] is not None
            hint = self.labels["overdue" if late else "warning"]
            warning = Gtk.Image(icon_name="dialog-warning-symbolic", tooltip_text=hint, css_classes=["warning"])
            warning.update_property([Gtk.AccessibleProperty.LABEL], [hint])
            line.append(warning)
        detail = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True)
        line.append(detail)
        strain_count = record.get("activeStrainCount")
        value = record["name"] if strain_count is None else f"{strain_count:n}"
        title = " · ".join(filter(None, (self.label(record["label"]), value)))
        if title:
            detail.append(Gtk.Label(label=title, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR,
                                    css_classes=["heading"]))
        if strain_count is not None and record["name"]:
            leader = f'{self.labels["topStrain"]} · {record["name"]}'
            detail.append(Gtk.Label(label=leader, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR))
        if record.get("dailyActivity"):
            self.daily_summary(detail, record["dailyActivity"])
        if record.get("stageDistribution") is not None:
            self.stage_summary(detail, record["stageDistribution"])
        share = record.get("strainShare") or record.get("stageShare")
        if share:
            ratio = f'{self.labels["activePlants"]} · {share["active"]:n} / {share["total"]:n}'
            detail.append(Gtk.Label(label=ratio, xalign=0, wrap=True))
            bar = Gtk.ProgressBar(fraction=share["active"] / share["total"])
            bar.update_property([Gtk.AccessibleProperty.LABEL], [ratio])
            detail.append(bar)
        counts = record.get("deadlineCounts") or record.get("locationCounts")
        if counts is not None:
            grid = Gtk.Grid(column_homogeneous=True, column_spacing=12, row_spacing=6)
            if record.get("deadlineCounts"):
                metrics = (("overdue", "overdue"), ("upcoming", "connectedWeek"))
            else:
                metrics = (("total", "plants"), ("active", "filterActive"),
                           ("planned", "planned"), ("due", "locationDue"))
            for index, (key, label) in enumerate(metrics):
                value = counts[key]
                text = f"{value:n} · {self.labels[label]}"
                metric = Gtk.Label(label=text, xalign=0, wrap=True, hexpand=True,
                                   wrap_mode=Pango.WrapMode.WORD_CHAR)
                if key in ("due", "overdue") and value:
                    metric.add_css_class("warning")
                grid.attach(metric, index % 2, index // 2, 1, 1)
            detail.append(grid)
        if comparison := record.get("stockComparison"):
            amounts = (("stockPeriodWithdrawn", record["detail"], comparison["withdrawnBar"]),
                       ("stockCurrentBalance", comparison["balance"], comparison["balanceBar"]))
            for index, (key, amount, fraction) in enumerate(amounts):
                detail.append(Gtk.Label(label=f'{self.labels[key]} · {amount}', xalign=0, wrap=True,
                                        wrap_mode=Pango.WrapMode.WORD_CHAR))
                detail.append(SegmentBar([0] * index + [fraction], peak=1))
        elif record["detail"]:
            value = record["detail"]
            count = record.get("harvestCount")
            if count is not None:
                unit = self.labels["harvestedPlant" if count == 1 else "harvestedPlants"]
                value = f"{display_number(value)} g · {count:n} {unit}"
            elif record["label"] == "harvestWeightGrams":
                value = display_number(value)
            detail.append(Gtk.Label(label=value, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR,
                                    selectable=not opens))
        if samples := record.get("readingTrend"):
            detail.append(ReadingTrend(samples))
        if record["at"] is not None:
            date = datetime.fromtimestamp(record["at"] / 1000)
            timestamp = display_date(date, "%x %H:%M")
            if record["warning"] and record["screen"] == "plant":
                timestamp = f'{self.labels["overdue"]} · {timestamp}'
            detail.append(Gtk.Label(label=timestamp, xalign=0, wrap=True, css_classes=["dim-label"]))
        if record["badge"]:
            line.append(Gtk.Label(label=self.label(record["badge"]), wrap=True, max_width_chars=16,
                                  css_classes=["caption", "accent"]))
        if opens:
            line.append(Gtk.Image(icon_name="go-next-symbolic", css_classes=["dim-label"]))
        return row

    def field_label(self, field):
        return " · ".join(filter(None, (field.get("subject"), self.label(field["label"]))))

    def add_field(self, field):
        if field["key"] == "harvestWeightGrams" and (
                not self.connection or self.current["screen"] == "guestTransition"):
            field = dict(field, required=True)
        kind = field["kind"]
        title = self.labels["overviewHint"] if kind == "sections" else self.field_label(field)
        prefix = self.selection_prefix()
        value = self.draft.get(field["key"], field["value"])
        if self.selecting_equipment():
            value = "true" if field["key"] in self.equipment else "false"
        if field["key"] == "caption" and not value and ("plantIds" in self.current or self.current["screen"] == "repot"):
            value = self.labels[self.current["screen"]]
        if self.connection and kind == "photo" and self.current["screen"] == "serverUploadImage":
            editor = WorkspacePhoto(self, title)
            self.fields[field["key"]] = field, editor
            self.form.append(editor)
            return
        block = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL if kind == "toggle" else Gtk.Orientation.VERTICAL, spacing=6)
        label = Gtk.Label(label=title + (" *" if field["required"] else ""), wrap=True, xalign=0, hexpand=True)
        block.append(label)
        if kind == "sections":
            editor = OverviewSections(field, value, self.labels)
        elif kind == "toggle":
            editor = Gtk.Switch(active=value == "true", valign=Gtk.Align.CENTER)
            if self.selecting_equipment() and field["key"] != "confirm":
                editor.connect("notify::active", self.toggle_equipment, {field["key"]})
            elif field["key"] == "confirm" or field["key"].startswith("review_") or (prefix and field["key"].startswith(prefix)):
                editor.connect("notify::active", self.update_actions)
        elif kind == "choice":
            options = {opt["value"]: with_icon(opt.get("icon"), opt["name"] or self.labels[opt["label"]])
                       for opt in field["options"]}
            if not field["required"]:
                keep = self.current["screen"] == "repot" and field["key"] in ("stage", "pot")
                options = {"": self.labels["keepValue" if keep else "unspecified"]} | options
            if value not in options:
                value = field["value"]
            editor = Gtk.DropDown.new_from_strings(list(options.values()))
            editor.values = list(options)
            editor.set_selected(editor.values.index(value) if value in options else Gtk.INVALID_LIST_POSITION)
            editor.set_enable_search(len(options) > 7)
        elif kind == "notes":
            editor = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, height_request=90)
            editor.get_buffer().set_text(value)
        else:
            editor = Gtk.Entry(text=value, visibility=kind != "password")
            if kind == "number":
                editor.set_input_purpose(Gtk.InputPurpose.DIGITS if field["key"] in
                                         ("order", "days", "flushDays", "start", "end") else Gtk.InputPurpose.NUMBER)
        if (prefix == "strain_" and kind != "toggle") or (field["key"] == "previous" and field["required"]):
            if kind == "choice":
                editor.connect("notify::selected", self.update_actions)
            elif kind == "notes":
                editor.get_buffer().connect("changed", self.update_actions)
            else:
                editor.connect("changed", self.update_actions)
        editor.update_property([Gtk.AccessibleProperty.LABEL, Gtk.AccessibleProperty.REQUIRED], [title, field["required"]])
        label.set_mnemonic_widget(editor)
        self.fields[field["key"]] = field, editor
        block.append(editor)
        self.form.append(block)

    @staticmethod
    def field_value(field, editor):
        kind = field["kind"]
        if kind == "photo":
            return ""
        if kind == "sections":
            return editor.value()
        if kind == "toggle":
            return "true" if editor.get_active() else "false"
        if kind == "choice":
            selected = editor.get_selected()
            return editor.values[selected] if selected < len(editor.values) else ""
        if kind == "notes":
            buffer = editor.get_buffer()
            return buffer.get_text(*buffer.get_bounds(), False)
        return editor.get_text()

    def submit(self, *_):
        if (self.pending or not self.save.get_visible() or self.search.get_text() != self.current["search"]
                or not self.selection_ready(self.selection_count())):
            return
        values = dict.fromkeys(self.equipment, "true") if self.selecting_equipment() else {}
        strain_batch = self.selection_prefix() == "strain_"
        for key, (field, editor) in self.fields.items():
            if key == "harvestWeightGrams" and not editor.get_parent().get_visible():
                values[key] = ""
                continue
            kind = field["kind"]
            value = self.field_value(field, editor)
            if strain_batch:
                value = value.strip()
            if kind == "number":
                value = value.strip().replace(",", ".")
            missing = field["required"] and kind != "photo" and not value.strip()
            if missing or (kind == "number" and value and not re.fullmatch(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)", value)):
                reason = "required" if missing else "invalidWorkspace"
                self.status.set_text(f'{self.field_label(field)} · {self.labels[reason]}')
                self.status.set_visible(True)
                editor.grab_focus()
                return
            values[key] = value
        self.load(self.current, values)

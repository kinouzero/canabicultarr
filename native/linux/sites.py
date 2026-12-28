"""GTK 4 host for the offline journal."""

import ctypes as c
import json
import platform
import re
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from pathlib import Path

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gdk", "4.0")
from gi.repository import GLib, Gtk, Pango

from image_tools import ImageToolsWindow, thumbnail
from photo_gallery import PhotoGrid
from file_explorer import FileExplorer, pick_media
from cards import icon, journal_rows, short_label
from inventory import InventoryBar, amount, ledger_entry, local_item
from appearance import AboutWindow, restore_palette, restore_theme
from display_locale import display_number, startup_language
from backup_window import BackupWindow, scheduled_backup
from plant_dashboard import BatchBar, Dashboard, PlantEditor, ReadingSuggestionButton, plant_row, plant_summary
from connection import ConnectionWindow, save_copy
from reminder_alerts import ReminderAlerts
from schedule import ScheduleWindow
from sensors import SensorWindow
from sharing import SharingServer
from sharing_window import SharingWindow
from strain_catalog import StrainCatalog, traits_label
from workspace import WorkspaceWindow

CANCEL = c.CFUNCTYPE(c.c_int32, c.c_void_p)
ROOT = Path(__file__).resolve().parents[1]
MAX_PHOTO = 10 * 1024 * 1024


@dataclass(frozen=True)
class Gallery:
    screen: str
    id: str
    name: str
    source: Gtk.Window
    page: int

    @property
    def location(self):
        return self.screen != "strainPhotos"

    @property
    def target(self):
        if self.location:
            return dict(locationType=self.screen.removesuffix("Photos"), locationId=self.id)
        return dict(strainId=self.id)


def read_entry_files(paths, current, cancelled):
    selected = list(current)
    remaining = MAX_PHOTO - sum(len(data) for _, data in current)
    if len(selected) + len(paths) > 10:
        return None, "entryFilesLimit"
    for path in paths:
        if cancelled.is_set():
            return None, "cancelled"
        if not path.is_file() or len(path.name) > 160:
            return None, "entryFilesInvalid"
        if path.stat().st_size > remaining:
            return None, "entryFilesLimit"
        with path.open("rb") as stream:
            data = stream.read(remaining + 1)
        if not data:
            return None, "entryFilesInvalid"
        if len(data) > remaining:
            return None, "entryFilesLimit"
        selected.append((path.name, data))
        remaining -= len(data)
    return selected, None


class Engine:
    def __init__(self, library, directory):
        self.directory = directory
        self.lib = c.CDLL(str(library.resolve()))
        self.lib.cana_v1_profile.argtypes = [
            c.c_char_p, c.c_char_p, c.c_char_p, c.c_void_p, c.c_int32, CANCEL, c.c_void_p,
        ]
        self.lib.cana_v1_profile.restype = c.c_void_p
        self.lib.cana_v1_connection.argtypes = [c.c_char_p, c.c_char_p]
        self.lib.cana_v1_connection.restype = c.c_void_p
        self.lib.cana_v1_connection_photo.argtypes = [c.c_char_p, c.c_char_p, c.c_void_p, c.c_int32]
        self.lib.cana_v1_connection_photo.restype = c.c_void_p
        self.lib.cana_v1_host.argtypes = [c.c_char_p, c.c_char_p, c.c_int32, c.c_char_p]
        self.lib.cana_v1_host.restype = c.c_void_p
        self.lib.cana_v1_backup.argtypes = [c.c_char_p, c.c_char_p, c.c_char_p, CANCEL, c.c_void_p]
        self.lib.cana_v1_backup.restype = c.c_void_p
        self.lib.cana_v1_image.argtypes = [c.c_void_p, c.c_int32, c.c_int32, c.c_int32, c.c_int32]
        self.lib.cana_v1_image.restype = c.c_void_p
        self.lib.cana_v1_estimate.argtypes = [c.c_double, c.c_double, c.c_double]
        self.lib.cana_v1_estimate.restype = c.c_double
        self.lib.cana_v1_check_update.argtypes = [c.c_char_p]
        self.lib.cana_v1_check_update.restype = c.c_void_p
        self.lib.cana_v1_free.argtypes = [c.c_void_p]
        self.lib.cana_v1_free.restype = None

    def check_update(self, version):
        result = self.lib.cana_v1_check_update(version.encode())
        if not result:
            raise OSError("Native update check failed")
        try:
            return json.loads(c.string_at(result))
        finally:
            self.lib.cana_v1_free(result)

    def analyze_image(self, pixels, width, height, heads):
        if not (1 <= width <= 1280 and 1 <= height <= 1280 and len(pixels) == width * height * 4):
            raise ValueError("Invalid RGBA frame")
        result = self.lib.cana_v1_image(pixels, len(pixels), width, height, int(heads))
        if not result:
            raise OSError("Native image analysis failed")
        try:
            return json.loads(c.string_at(result))
        finally:
            self.lib.cana_v1_free(result)

    def backup(self, file, operation, password, cancelled):
        if operation != "verify":
            self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        request = json.dumps({"operation": operation, "password": "" if operation == "previous" else password}).encode()
        check = CANCEL(lambda _: int(cancelled.is_set()))
        result = self.lib.cana_v1_backup(str(self.directory).encode(), str(file).encode(), request, check, None)
        if not result:
            return {"error": "storageUnavailable"}
        try:
            return json.loads(c.string_at(result))
        finally:
            self.lib.cana_v1_free(result)

    def shared_site(self, site_id, local, request):
        result = self.lib.cana_v1_host(str(self.directory).encode(), site_id.encode(), int(local), request)
        if not result:
            raise OSError("Native sharing call failed")
        try:
            raw = c.string_at(result)
            c.memset(result, 0, len(raw))
            return raw
        finally:
            self.lib.cana_v1_free(result)

    def connection(self, operation, **options):
        photo = options.pop("photo", None)
        request = json.dumps({"operation": operation, **options}, ensure_ascii=False).encode()
        if len(request) > 32768:
            return {"error": "invalidRequest"}
        root = str(self.directory).encode()
        if photo is None:
            result = self.lib.cana_v1_connection(root, request)
        elif 0 < len(photo) <= 2_097_152:
            result = self.lib.cana_v1_connection_photo(root, request, photo, len(photo))
        else:
            return {"error": "photoHint"}
        if not result:
            return {"error": "storageUnavailable"}
        try:
            raw = c.string_at(result)
            c.memset(result, 0, len(raw))
            return json.loads(raw)
        finally:
            self.lib.cana_v1_free(result)

    def execute(self, command, cancelled, photo=None, *, files=()):
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        check = CANCEL(lambda _: int(cancelled.is_set()))
        data = None
        if files:
            command = dict(command, files=[dict(name=name, size=len(content)) for name, content in files])
            data = b"".join(content for _, content in files)
        elif photo is not None:
            document = command.get("operation") in ("addDocument", "replaceDocument")
            invalid = "invalidDocument" if document else "invalidMedia"
            if not photo.is_file():
                return {"error": invalid}
            with photo.open("rb") as stream:
                data = stream.read(MAX_PHOTO + 1)
            if not data or len(data) > MAX_PHOTO:
                return {"error": invalid}
        request = json.dumps(command, ensure_ascii=False).encode()
        result = self.lib.cana_v1_profile(
            str(self.directory).encode(), None, request, data, len(data) if data else 0, check, None,
        )
        if not result:
            raise OSError("Native call failed")
        try:
            reply = json.loads(c.string_at(result))
            photos = command["operation"] == "photoLibrary" or command.get("photosOnly")
            gallery = photos or command["operation"] in ("browseFolder", "documentVersions")
            preview_size = (320, 240) if photos else (200, 140) if gallery else (640, 320)
            if command["operation"] == "listEntries":
                preview_size = (156, 156)
            covers = {}
            bounds = (480, 300) if command.get("gallery") else (216, 144)
            for row in reply["data"]:
                if cancelled.is_set():
                    break
                if command.get("includeCovers") and (cover := row.get("coverPath")):
                    if cover not in covers:
                        covers[cover] = thumbnail(cover, bounds)
                    row["cover"] = covers[cover]
                path = row.get("path" if gallery else "photoPath")
                if path and command["operation"] != "openDocument":
                    row["preview"] = thumbnail(path, preview_size)
            return reply
        finally:
            self.lib.cana_v1_free(result)


class SupplyRow(Gtk.Box):
    def __init__(self, item, labels, fertilizer, remove):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=4)
        self.item_id = item["id"]
        self.labels = labels
        self.append(Gtk.Label(label=item["name"], xalign=0, wrap=True))
        self.per_liter = Gtk.CheckButton(label=labels["careDose"], active=fertilizer, visible=fertilizer)
        self.append(self.per_liter)
        fields = Gtk.Box(spacing=6)
        self.quantity = Gtk.Entry(hexpand=True)
        fields.append(self.quantity)
        self.remove_button = Gtk.Button(label=labels["careRemove"])
        self.remove_button.connect("clicked", lambda _: remove(self))
        fields.append(self.remove_button)
        self.append(fields)
        self.total = Gtk.Label(xalign=0)
        self.append(self.total)

    def update_total(self, volume):
        dose = self.per_liter.get_active()
        prompt = self.labels["careDose" if dose else "careQuantity"]
        self.quantity.set_placeholder_text(prompt)
        self.quantity.update_property([Gtk.AccessibleProperty.LABEL], [prompt])
        values = [value.strip().replace(",", ".") for value in (volume, self.quantity.get_text())]
        self.total.set_visible(False)
        if dose and all(re.fullmatch(r"[0-9]{1,9}(\.[0-9]{1,3})?", v) and 0 < Decimal(v) <= 1_000_000 for v in values):
            amount = format(Decimal(values[0]) * Decimal(values[1]), "f")
            amount = display_number(amount)
            self.total.set_text(f'{self.labels["careQuantity"]} · {amount}')
            self.total.set_visible(True)

    def data(self):
        return dict(itemId=self.item_id, quantity=self.quantity.get_text(), perLiter=self.per_liter.get_active())


class SitesWindow(Gtk.ApplicationWindow):
    def __init__(self, application, engine):
        super().__init__(application=application, default_width=1080, default_height=760)
        self.language = startup_language(engine.directory)
        self.labels = json.loads((ROOT / "strings" / f"{self.language}.json").read_text(encoding="utf-8"))
        self.set_title("Canabicultarr")
        self.engine = engine
        self.theme = restore_theme(engine.directory)
        restore_palette(self)
        self.worker = ThreadPoolExecutor(max_workers=1)
        self.pending = None
        self.closed = False
        self.chooser = None
        self.page = 1
        self.has_next = False

        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12,
                      margin_top=20, margin_bottom=20, margin_start=20, margin_end=20)
        self.views = Gtk.Stack()
        self.set_child(self.views)
        self.views.add_named(box, "local")
        header = Gtk.Box(spacing=12)
        self.back = Gtk.Button(label=self.labels["back"])
        self.back.connect("clicked", self.go_back)
        header.append(self.back)
        self.heading = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.END, hexpand=True, css_classes=["title-1"])
        self.inventory_icon = icon("inventory", 24)
        self.inventory_icon.set_visible(False)
        header.append(self.inventory_icon)
        self.photo_icon = icon("image", 24)
        self.photo_icon.set_visible(False)
        header.append(self.photo_icon)
        header.append(self.heading)
        self.stock_balance = Gtk.Label(visible=False, selectable=True, css_classes=["stock-balance"])
        header.append(self.stock_balance)
        self.workspace = Gtk.Button(label=self.labels["workspace"], visible=False)
        self.workspace.connect("clicked", self.open_workspace)
        header.append(self.workspace)
        self.about = Gtk.Button(icon_name="help-about-symbolic", tooltip_text=self.labels["aboutNative"], visible=False)
        self.about.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["aboutNative"]])
        self.about.connect("clicked", lambda _: AboutWindow(self).present())
        header.append(self.about)
        self.settings = Gtk.Button(label=self.labels["modeSettings"])
        self.settings.connect("clicked", lambda _: self.views.set_visible_child_name("choose"))
        header.append(self.settings)
        box.append(header)
        self.plant_context = short_label("", "dim-label")
        self.plant_context.set_selectable(True)
        box.append(self.plant_context)
        self.plant_facts = Gtk.ScrolledWindow(visible=False, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                             max_content_height=220, propagate_natural_height=True)
        self.plant_pot = Gtk.Button(visible=False)
        self.plant_pot.connect("clicked", self.open_plant_pots)
        self.readonly_pot = Gtk.Frame(visible=False, css_classes=["stage-summary"])
        box.append(self.plant_facts)
        self.plant_suggestion = ReadingSuggestionButton(self)
        box.append(self.plant_suggestion)
        self.strains = Gtk.Button(label=self.labels["strains"])
        self.strains.connect("clicked", self.open_catalog)
        self.current_plant = None
        self.sharing = SharingServer(engine, self.worker, self.sharing_lost)
        self.sharing_window = None
        self.share = Gtk.Button()
        self.share.connect("clicked", self.show_sharing)
        box.append(self.share)
        self.hint = Gtk.Label(xalign=0, wrap=True)
        box.append(self.hint)
        self.inventory = Gtk.Button(label=self.labels["inventory"])
        self.inventory.connect("clicked", self.open_inventory)
        self.tools = Gtk.Box(spacing=8, homogeneous=True)
        self.schedule_buttons = {}
        for key in ("agenda", "cycle", "reminders"):
            button = Gtk.Button(label=self.labels[key])
            button.connect("clicked", self.open_schedule, key)
            self.schedule_buttons[key] = button
            self.tools.append(button)
        self.tools.append(self.inventory)
        self.tools.append(self.strains)
        self.library = Gtk.Button(label=self.labels["photoLibrary"])
        self.library.connect("clicked", self.open_library)
        self.tools.append(self.library)
        self.explorer = Gtk.Button(label=self.labels["fileExplorer"])
        self.explorer.connect("clicked", lambda _: FileExplorer(self).present())
        self.tools.append(self.explorer)
        self.library_page = None
        self.gallery = None
        self.sensors = Gtk.Button(label=self.labels["bleOpen"])
        self.sensors.connect("clicked", lambda _: SensorWindow(self).present())
        self.tools.append(self.sensors)
        self.light_references = {}
        self.image_tools = Gtk.Button(label=self.labels["nativeTools"])
        self.image_tools.connect("clicked", lambda _: ImageToolsWindow(self).present())
        self.tools.append(self.image_tools)
        box.append(self.tools)
        self.site_page = None
        self.stock_item = None
        self.stock_movement_count = None
        self.stock_bar = InventoryBar(self)
        box.append(self.stock_bar)
        self.stock_options = Gtk.Box(spacing=12)
        self.units = ("piece", "g", "kg", "ml", "l", "m")
        self.unit = Gtk.DropDown.new_from_strings([self.labels["stockPiece"], *self.units[1:]])
        self.decimals = Gtk.DropDown.new_from_strings(["0", "1", "2", "3"])
        for picker, title in ((self.unit, "unit"), (self.decimals, "decimalPlaces")):
            picker.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[title]])
            self.stock_options.append(Gtk.Label(label=self.labels[title]))
            self.stock_options.append(picker)
        self.unit.connect("notify::selected", self.set_precision)
        self.set_precision()
        self.direction = Gtk.DropDown.new_from_strings([self.labels["stockIn"], self.labels["stockOut"]])
        self.direction.set_tooltip_text(self.labels["movement"])
        self.direction.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["movement"]])
        self.file_bar = Gtk.Box(spacing=12)
        self.files = Gtk.Button(label=self.labels["filesTab"], hexpand=True)
        self.files.connect("clicked", self.toggle_files)
        self.tools.append(self.files)
        self.photos_only = Gtk.Switch(valign=Gtk.Align.CENTER)
        self.photos_only.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["photosOnly"]])
        self.photos_only.connect("notify::active", self.filter_files)
        self.photos_label = Gtk.Label(label=self.labels["photosOnly"], mnemonic_widget=self.photos_only)
        self.choose_photo = Gtk.Button(label=self.labels["choosePhoto"])
        self.choose_photo.connect("clicked", self.open_library)
        self.import_photo = Gtk.Button(label=self.labels["importPhoto"])
        self.import_photo.connect("clicked", self.pick_photo)
        self.photo_term = ""
        self.photo_search = Gtk.SearchEntry(placeholder_text=self.labels["searchPhotos"], hexpand=True)
        self.photo_search.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["searchPhotos"]])
        self.photo_search.connect("search-changed", self.search_library)
        self.photo_search.connect("activate", self.search_library)
        self.photo_refresh = Gtk.Button(child=icon("refresh"), tooltip_text=self.labels["refresh"], visible=False)
        self.photo_refresh.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["refresh"]])
        self.photo_refresh.connect("clicked", lambda _: self.run(self.page, refresh_context=True))
        for widget in (self.photos_label, self.photos_only, self.photo_search,
                       self.photo_refresh, self.choose_photo, self.import_photo):
            self.file_bar.append(widget)
        box.append(self.file_bar)
        self.care_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, visible=False)
        self.care_keys = ["localNote"]
        self.care_hint = Gtk.Label(xalign=0, wrap=True, css_classes=["dim-label"], visible=False)
        self.care_warning = Gtk.Label(label=self.labels["stageCareUnavailable"], xalign=0, wrap=True,
                                      css_classes=["warning"], visible=False)
        self.care_kind = Gtk.DropDown.new_from_strings([self.labels[key] for key in self.care_keys])
        self.care_detail = Gtk.Entry()
        self.care_item = Gtk.DropDown.new_from_strings([self.labels["careAdd"]])
        self.care_item.set_enable_search(True)
        self.care_limit = Gtk.Label(label=self.labels["careItemLimit"], xalign=0, wrap=True)
        self.supplies = []
        self.supply_rows = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        self.supply_scroll = Gtk.ScrolledWindow(child=self.supply_rows, propagate_natural_height=True,
                                                max_content_height=180, visible=False)
        self.care_items = []
        self.more_items = False
        for control, key in ((self.care_kind, "localAction"), (self.care_item, "careAdd")):
            control.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[key]])
        for control in (self.care_kind, self.care_hint, self.care_warning, self.care_detail, self.supply_scroll,
                        self.care_item, self.care_limit):
            self.care_box.append(control)
        self.care_handler = self.care_kind.connect("notify::selected", self.change_care)
        self.care_item.connect("notify::selected", self.add_supply)
        self.care_detail.connect("changed", self.update_totals)
        self.reset_care()
        box.append(self.care_box)
        self.name = Gtk.Entry(hexpand=True)
        self.name.connect("activate", self.create)
        self.input_line = Gtk.Box(spacing=12)
        for field in (self.direction, self.name, self.stock_options):
            self.input_line.append(field)
        box.append(self.input_line)
        self.dashboard = Dashboard(self)
        self.editor = None
        box.append(self.dashboard)
        self.form = form = Gtk.Box(spacing=12)
        self.entry_files = []
        self.file_rows = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
        self.selection = Gtk.ScrolledWindow(child=self.file_rows, max_content_height=120,
                                            propagate_natural_height=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        box.append(self.selection)
        self.attach = Gtk.Button(label=self.labels["entryAddFiles"], tooltip_text=self.labels["entryFilesHint"])
        self.attach.connect("clicked", self.pick_photo)
        form.append(self.attach)
        self.action = Gtk.Button(css_classes=["suggested-action"])
        self.action.connect("clicked", self.create)
        form.append(self.action)
        box.append(form)
        self.status = Gtk.Label(xalign=0, wrap=True, visible=False)
        self.status_line = Gtk.Box(spacing=12, visible=False)
        self.status_icon = icon("inventory", 24)
        self.status_icon.set_visible(False)
        self.status_line.append(self.status_icon)
        self.journal_empty = icon("journal", 24)
        self.journal_empty.set_visible(False)
        self.status_line.append(self.journal_empty)
        self.photo_empty = icon("image", 24)
        self.photo_empty.set_visible(False)
        self.photo_spinner = Gtk.Spinner(visible=False)
        self.status_line.append(self.photo_empty)
        self.status_line.append(self.photo_spinner)
        self.status_line.append(self.status)
        self.status.connect("notify::label", self.update_status)
        box.append(self.status_line)
        self.sites = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"],
                                 valign=Gtk.Align.START, show_separators=True)
        self.sites.connect("row-activated", self.open_row)
        self.batch = BatchBar(self)
        form.prepend(self.batch.toggle)
        box.append(self.batch)
        self.list_scroll = Gtk.ScrolledWindow(child=self.sites, vexpand=True)
        box.append(self.list_scroll)
        self.photos = PhotoGrid(self)
        self.photo_scroll = Gtk.ScrolledWindow(child=self.photos, vexpand=True, visible=False,
                                               hscrollbar_policy=Gtk.PolicyType.NEVER)
        box.append(self.photo_scroll)
        self.buttons = []
        self.pages = pages = Gtk.Box(spacing=12, homogeneous=True)
        for key, step in (("previous", -1), ("refresh", 0), ("next", 1)):
            button = Gtk.Button(label=self.labels[key])
            button.connect("clicked", lambda _, delta=step: self.run(self.page + delta, refresh_context=delta == 0))
            self.buttons.append(button)
            pages.append(button)
        self.photo_page = Gtk.Label(visible=False)
        pages.insert_child_after(self.photo_page, self.buttons[0])
        box.append(pages)
        self.connect("close-request", self.close_window)
        self.parents = []
        self.depth = 0
        self.hosting = False
        self.alerts = ReminderAlerts(self)
        self.start_server = engine.directory / "open-server"
        self.views.add_named(self.mode_picker(), "choose")
        if self.start_server.is_file():
            self.views.set_visible_child_name("choose")
            GLib.idle_add(self.open_server)
        elif (engine.directory / "profile.sqlite").is_file():
            self.show_page(1)
        else:
            self.views.set_visible_child_name("choose")

        self.backup_cancelled = threading.Event()
        self.control_job = None
        self.control_timer = GLib.timeout_add_seconds(20, self.check_equipment)
        self.backup_timer = GLib.timeout_add_seconds(900, self.check_backups)
        self.check_backups()

    def check_equipment(self):
        if not self.closed and (self.control_job is None or self.control_job.done()):
            request = {"operation": "workspace", "screen": "desktopControlTick",
                       "id": datetime.now().strftime("%Y%m%d%H%M")}
            self.control_job = self.worker.submit(self.engine.execute, request, self.backup_cancelled)
            self.control_job.add_done_callback(lambda future: GLib.idle_add(self.background_result, future))
        return GLib.SOURCE_CONTINUE

    def check_backups(self):
        if not self.sharing.site and (self.engine.directory / "automatic-backups" / "index.json").is_file():
            job = self.worker.submit(scheduled_backup, self.engine, "scheduleTick", "", self.backup_cancelled)
            job.add_done_callback(lambda future: GLib.idle_add(self.background_result, future))
        return GLib.SOURCE_CONTINUE

    def background_result(self, future):
        if not self.closed:
            try:
                error = future.result()["error"]
            except (OSError, ValueError, GLib.Error):
                error = "storageUnavailable"
            if error:
                self.status.set_text(self.labels[error])
        return GLib.SOURCE_REMOVE

    def device_tools(self, host, references):
        tools = Gtk.Box(spacing=8, halign=Gtk.Align.END, hexpand=True)

        def open_tool(_, build):
            window = build()
            window.set_transient_for(host)
            window.present()

        for key, icon, build in (
                ("nativeTools", "camera-photo-symbolic", lambda: ImageToolsWindow(self, references)),
                ("bleTitle", "bluetooth-symbolic", lambda: SensorWindow(self)),
                ("aboutNative", "help-about-symbolic", lambda: AboutWindow(self))):
            button = Gtk.Button(icon_name=icon, tooltip_text=self.labels[key])
            button.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[key]])
            button.connect("clicked", open_tool, build)
            tools.append(button)
        return tools

    def mode_picker(self):
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=16,
                      margin_top=20, margin_bottom=20, margin_start=20, margin_end=20)
        box.append(Gtk.Label(label=self.labels["modeTitle"], xalign=0, wrap=True, css_classes=["title-1"]))

        def option(title, help_key, action):
            content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6,
                              margin_top=8, margin_bottom=8, margin_start=8, margin_end=8)
            content.append(Gtk.Label(label=self.labels[title], xalign=0, wrap=True, css_classes=["heading"]))
            content.append(Gtk.Label(label=self.labels[help_key], xalign=0, wrap=True))
            button = Gtk.Button(child=content)
            button.update_property([Gtk.AccessibleProperty.LABEL, Gtk.AccessibleProperty.DESCRIPTION],
                                   [self.labels[title], self.labels[help_key]])
            button.connect("clicked", lambda _: action())
            box.append(button)
            return button

        self.local_choice = option("modeLocal", "modeLocalHelp", self.open_local)
        self.server_choice = option("server", "modeServerHelp", self.open_server)
        self.host_choice = option("modeHost", "modeHostHelp", self.open_host)
        self.active_host = Gtk.Label(xalign=0, wrap=True, visible=False)
        box.append(self.active_host)
        self.backup = Gtk.Button(label=self.labels["backupOpen"], halign=Gtk.Align.START)
        self.backup.connect("clicked", lambda *_: BackupWindow(self).present())
        actions = Gtk.Box(spacing=12)
        actions.append(self.backup)
        actions.append(self.device_tools(self, self.light_references))
        box.append(actions)
        box.append(Gtk.Label(label=self.labels["modeHint"], xalign=0, wrap=True, css_classes=["dim-label"]))
        self.mode_error = Gtk.Label(label=self.labels["modeWriteError"], xalign=0, wrap=True, visible=False)
        box.append(self.mode_error)
        return Gtk.ScrolledWindow(child=box, hscrollbar_policy=Gtk.PolicyType.NEVER)

    def remember_server(self, connected):
        try:
            if connected and not self.start_server.is_file():
                self.engine.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
                self.start_server.touch(mode=0o600, exist_ok=False)
            elif not connected:
                self.start_server.unlink(missing_ok=True)
            self.mode_error.set_visible(False)
        except OSError:
            self.mode_error.set_visible(True)

    def open_server(self):
        if not self.closed and self.views.get_visible_child_name() == "choose":
            ConnectionWindow(self).present()
        return GLib.SOURCE_REMOVE

    def open_local(self, hosting=False):
        self.remember_server(False)
        self.hosting = hosting
        self.views.set_visible_child_name("local")
        self.show_page(self.page)

    def open_host(self):
        if self.sharing.site:
            self.show_sharing()
        else:
            self.open_local(hosting=True)

    def show_sharing(self, *_, site=None):
        if self.pending:
            return
        selected = self.sharing.site or site or (self.parents[0][:2] if self.depth == 1 else None)
        if not selected:
            return
        self.hosting = False
        self.update_sharing()
        self.sharing_window = SharingWindow(self, selected)
        self.sharing_window.present()

    def sharing_lost(self):
        if self.closed:
            return
        self.update_sharing()
        self.status.set_text(self.labels["sharingFailed"])
        if self.sharing_window:
            self.sharing_window.run()

    def update_sharing(self):
        active = self.sharing.site
        self.share.set_visible(bool(active) or (self.depth == 1 and not self.gallery))
        self.workspace.set_label(self.labels["stockByLocation" if self.stock_item else "workspace"])
        self.workspace.set_visible(not self.hosting and (self.site_page is None or self.stock_item is not None)
                                   and self.library_page is None and not self.gallery)
        title = f'{self.labels["sharingOn"]} · {active[0]}' if active else self.labels["shareSite"]
        self.share.set_label(title)
        self.share.get_child().set_ellipsize(Pango.EllipsizeMode.END)
        self.backup.set_sensitive(not active)
        self.backup.set_tooltip_text(self.labels["backupSharing"] if active else None)
        self.active_host.set_visible(bool(active))
        self.active_host.set_text(title if active else "")
        self.hint.set_text(self.labels["sharingScope" if active else "modeHostNext" if self.hosting else "hint"])

    def set_precision(self, *_):
        piece = self.unit.get_selected() == 0
        self.decimals.set_selected(0 if piece else 3)
        self.decimals.set_sensitive(not piece)

    def present_agenda(self):
        # Keep the active editor or modal in front instead of stacking another dialog on it.
        for window in Gtk.Window.list_toplevels():
            if window.get_transient_for() != self or not window.get_visible() or not window.get_modal():
                continue
            if isinstance(window, ScheduleWindow):
                if window.editor:
                    window.editor.present()
                    return
                if window.view == "agenda":
                    window.show_all_sites()
            window.present()
            return
        if self.pending or self.chooser or self.views.get_visible_child_name() != "local":
            self.present()
            return
        self.open_schedule(None, "agenda", all_sites=True)

    def open_workspace(self, *_):
        if (self.pending or self.closed or self.hosting or self.views.get_visible_child_name() != "local"):
            return
        if self.site_page is not None:
            if self.stock_item:
                WorkspaceWindow(self, "stockPlaces", self.stock_item["id"]).present()
            return
        screen = ("home", "site", "plant")[self.depth]
        target = self.parents[-1][1] if self.depth else ""
        WorkspaceWindow(self, screen, target).present()

    def plant_removed(self, plant_id):
        # A family link may have opened a different plant from the one under the workspace.
        if self.depth == 2 and self.parents[-1][1] == plant_id:
            self.current_plant = None
            self.go_back()
            return
        self.batch.selected.pop(plant_id, None)
        self.run(self.page, refresh_context=True, keep_selection=True)

    def open_schedule(self, _, key, *, all_sites=False):
        if self.pending or self.closed:
            return
        plant = self.parents[-1] if key != "agenda" and self.depth else None
        site = self.parents[0] if key == "agenda" and self.depth and not all_sites else None
        ScheduleWindow(self, key, plant, site).present()

    def open_catalog(self, *_):
        self.catalog = StrainCatalog(self, self.current_plant if self.depth == 2 else None)
        self.catalog.present()

    def open_plant_pots(self, *_):
        if self.pending or self.closed or self.depth != 2 or not self.current_plant.get("canManagePot"):
            return
        WorkspaceWindow(self, "plantPots", self.current_plant["id"],
                        on_saved=lambda: self.run(self.page if self.browsing_files else 1, refresh_context=True)).present()

    def show_plant_pot(self, plant):
        for tile in (self.plant_pot, self.readonly_pot):
            if tile.get_parent():
                tile.get_parent().set_child(None)
        editable = bool(plant.get("canManagePot"))
        pot = plant.get("currentPot")
        self.plant_pot.set_visible(editable)
        self.readonly_pot.set_visible(bool(pot) and not editable)
        if not (editable or pot):
            return None
        action = self.labels["serverPlantPots" if pot else "serverAssignPot"]
        row = Gtk.Box(spacing=8)
        row.append(icon("pot"))
        summary = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=2, valign=Gtk.Align.CENTER)
        if pot:
            summary.append(short_label(self.labels["currentPot"], "caption", "dim-label"))
        value = short_label(pot or action)
        value.set_ellipsize(Pango.EllipsizeMode.MIDDLE)
        summary.append(value)
        row.append(summary)
        if editable:
            row.append(icon("edit" if pot else "plus"))
            self.plant_pot.set_child(row)
            self.plant_pot.set_tooltip_text(action)
            self.plant_pot.update_property([Gtk.AccessibleProperty.LABEL], [f"{action} · {pot}" if pot else action])
            return self.plant_pot
        self.readonly_pot.set_child(row)
        return self.readonly_pot

    def set_plant_context(self, plant):
        self.current_plant = plant
        self.plant_facts.set_child(plant_summary(plant, self.labels, self.show_plant_pot(plant)))
        self.plant_suggestion.show_for(plant)
        location = "  ›  ".join(filter(None, (self.parents[0][0], plant.get("room"), plant.get("zone"))))
        identity = " · ".join(filter(None, ("#" + plant["id"][:8], location, traits_label(plant, self.labels))))
        self.plant_context.set_text(identity)
        self.plant_context.set_tooltip_text(identity)
        if self.depth == 2 and not plant.get("name"):
            title = plant["strain"]
            self.heading.set_text(title)
            self.heading.set_tooltip_text(title)
            self.parents[-1] = (title, *self.parents[-1][1:])

    def update_status(self, label, *_):
        visible = bool(label.get_text())
        self.status_line.set_visible(visible)
        label.set_visible(visible)

    def open_stock_workspace(self, screen, item_id=""):
        if not self.pending and not self.closed and self.site_page is not None:
            WorkspaceWindow(self, screen, item_id).present()

    def open_inventory(self, *_):
        self.stock_bar.search.set_text("")
        self.stock_bar.low.set_active(False)
        self.site_page = self.page
        self.show_page(1)

    def show_page(self, page):
        self.depth = len(self.parents)
        self.update_sharing()
        inventory = self.site_page is not None
        home = not inventory and not self.depth and not self.hosting
        self.tools.set_visible(home or self.depth > 0)
        self.about.set_visible(home)
        self.strains.set_label(self.labels["strain" if self.depth == 2 else "strains"])
        self.inventory.set_visible(home)
        self.library.set_visible(home)
        self.explorer.set_visible(home)
        self.tools.set_homogeneous(not home)
        self.schedule_buttons["agenda"].set_label(self.labels["agendaSite" if self.depth == 1 else "agenda"])
        self.sensors.set_visible(home)
        self.image_tools.set_visible(home)
        for key, button in self.schedule_buttons.items():
            button.set_visible((home or self.depth == 1) if key == "agenda" else self.depth == 2)
        movement = self.stock_item is not None
        self.inventory_icon.set_visible(inventory)
        self.stock_bar.set_visible(inventory)
        self.stock_balance.set_visible(movement)
        if inventory and not movement:
            self.stock_bar.show_item(None)
        # Keep the existing create/cancel action and keyboard handling on one line in inventory.
        target = self.input_line if inventory else self.form
        if self.action.get_parent() != target:
            self.action.get_parent().remove(self.action)
            target.append(self.action)
        self.form.set_visible(not inventory)
        self.stock_options.set_visible(inventory and not movement)
        self.direction.set_visible(movement)
        self.direction.set_selected(0)
        self.hint.set_visible(home or self.hosting)
        self.back.set_visible(self.depth > 0 or inventory)
        self.settings.set_visible(self.depth == 0 and not inventory)
        self.heading.set_text(self.parents[-1][0] if self.parents else self.labels["title"])
        self.plant_context.set_visible(self.depth == 2 and not inventory)
        self.plant_facts.set_visible(self.depth == 2 and not inventory)
        if self.depth != 2 or inventory:
            self.plant_pot.set_visible(False)
            self.plant_suggestion.set_visible(False)
        if inventory:
            self.heading.set_text(self.stock_item["name"] if self.stock_item else self.labels["inventory"])
            if self.stock_item:
                self.show_stock_balance()
        self.heading.set_tooltip_text(self.heading.get_text())
        key = "quantity" if movement else "itemName" if inventory else ("name", "strain", "note")[self.depth]
        self.name.set_placeholder_text(self.labels[key])
        self.name.set_text("")
        self.batch.toggle.set_active(False)
        self.batch.toggle.set_visible(self.depth == 1)
        self.action.get_parent().set_halign(Gtk.Align.END if self.depth == 1 else Gtk.Align.FILL)
        self.dashboard.set_visible(self.depth == 1)
        if self.depth == 1:
            self.dashboard.open(self.parents[-1][1])
        self.show_files(False)
        self.reset_care()
        self.set_entry_files([])
        self.page = page
        self.has_next = False
        self.clear_rows()
        self.run(page, refresh_context=self.depth == 2)

    def reset_care(self):
        self.care_id = str(uuid.uuid4())
        self.active_care = None
        self.care_drafts = {}
        self.water_liters = ""
        self.watering_products = []
        self.watering_warning = ""
        self.watering_hint = ""
        with self.care_kind.handler_block(self.care_handler):
            self.care_kind.set_selected(0)
        self.change_care()

    def change_care(self, *_):
        index = self.care_kind.get_selected()
        if index >= len(self.care_keys):
            return
        kind = self.care_keys[index]
        if kind == self.active_care:
            return
        self.care_kind.set_visible(len(self.care_keys) > 1)
        if self.active_care:
            self.care_drafts[self.active_care] = (self.care_detail.get_text(), self.supplies)
        for row in self.supplies:
            self.supply_rows.remove(row)
        self.active_care = kind
        if kind in self.care_drafts:
            value, self.supplies = self.care_drafts.pop(kind)
        else:
            value = self.water_liters if kind in ("wateringPlain", "wateringWithFertilizer") else ""
            self.supplies = []
            if kind == "wateringWithFertilizer":
                items = {item["id"]: item for item in self.care_items}
                self.supplies = [self.make_supply(items[line["itemId"]], line["quantity"])
                                 for line in self.watering_products if line["itemId"] in items]
        for row in self.supplies:
            self.supply_rows.append(row)
        self.care_detail.set_text(value)
        self.update_totals()
        detail = self.labels["careType" if kind == "maintenance" else "waterLiters"]
        self.care_detail.set_placeholder_text(detail)
        self.care_detail.update_property([Gtk.AccessibleProperty.LABEL], [detail])
        self.care_detail.set_visible(kind != "localNote")
        self.show_supply_choices()

    def update_totals(self, *_):
        for row in self.supplies:
            row.update_total(self.care_detail.get_text())

    def make_supply(self, item, quantity=""):
        row = SupplyRow(item, self.labels, self.active_care == "wateringWithFertilizer", self.remove_supply)
        row.quantity.set_text(quantity)
        row.per_liter.connect("toggled", self.update_totals)
        row.quantity.connect("changed", self.update_totals)
        return row

    def add_supply(self, *_):
        index = self.care_item.get_selected()
        if not 0 < index <= len(self.available_supplies):
            return
        item = self.available_supplies[index - 1]
        if any(row.item_id == item["id"] for row in self.supplies) or len(self.supplies) >= 20:
            return
        row = self.make_supply(item)
        self.supplies.append(row)
        self.supply_rows.append(row)
        self.update_totals()
        # GTK still holds the selected item until notify::selected returns.
        GLib.idle_add(self.show_supply_choices)
        row.quantity.grab_focus()

    def remove_supply(self, row):
        self.supplies.remove(row)
        self.supply_rows.remove(row)
        self.show_supply_choices()

    def show_supply_choices(self):
        selected = {row.item_id for row in self.supplies}
        self.available_supplies = [item for item in self.care_items if item["id"] not in selected]
        names = [self.labels["careAdd"], *[item["name"] for item in self.available_supplies]]
        self.care_item.set_model(Gtk.StringList.new(names))
        self.care_item.set_selected(0)
        stock = self.active_care in ("maintenance", "wateringWithFertilizer")
        self.supply_scroll.set_visible(bool(selected))
        self.care_item.set_visible(stock and bool(self.available_supplies) and len(selected) < 20)
        self.care_limit.set_visible(stock and self.more_items)
        warning_kind = "wateringPlain" if self.watering_warning == "wateringFlush" else "wateringWithFertilizer"
        warning = self.watering_warning if self.active_care == warning_kind else ""
        if self.active_care not in self.care_keys:
            warning = "stageCareUnavailable"
        self.care_warning.set_text(self.labels.get(warning, ""))
        self.care_warning.set_visible(bool(warning))
        self.care_hint.set_text(self.labels.get(self.watering_hint, ""))
        self.care_hint.set_visible(bool(self.watering_hint) and self.active_care != "maintenance"
                                   and self.active_care in self.care_keys)

    def load_care_items(self, result):
        preferred = result.get("wateringPreferred", "")
        keys = ["localNote", *sorted(result["careActions"], key=lambda key: key != preferred)]
        if keys != self.care_keys:
            # Never silently change a draft into a note when a stage setting changes.
            self.care_keys = keys
            unavailable = self.active_care not in keys
            with self.care_kind.handler_block(self.care_handler):
                self.care_kind.set_model(Gtk.StringList.new([self.labels[key] for key in keys]))
                self.care_kind.set_selected(Gtk.INVALID_LIST_POSITION if unavailable else keys.index(self.active_care))
            self.care_kind.set_visible(unavailable or len(keys) > 1)
        self.water_liters = result.get("waterLiters", "")
        self.watering_products = result.get("wateringProducts", [])
        self.watering_warning = result.get("wateringWarning", "")
        self.watering_hint = result.get("wateringHint", "")
        self.care_items = result.get("careItems", [])
        self.more_items = result.get("moreCareItems", False)
        self.show_supply_choices()

    @property
    def photo_mode(self):
        return self.browsing_files and (self.library_page is not None or self.gallery is not None
                                        or self.photos_only.get_active())

    @property
    def photo_target(self):
        if self.gallery:
            return self.gallery.target
        if self.depth == 2:
            return {"plantId": self.parents[-1][1]}
        return {}

    def open_gallery(self, source, screen, target, name):
        if self.pending or self.closed:
            return
        self.gallery = Gallery(screen, target, name, source, self.page)
        source.set_visible(False)
        self.batch.toggle.set_active(False)
        self.batch.toggle.set_visible(False)
        self.dashboard.set_visible(False)
        self.set_library(None)
        self.filter_files()

    def open_library(self, *_):
        self.set_library(self.page)
        self.filter_files()
        self.photo_search.grab_focus()

    def set_library(self, source_page):
        self.library_page = source_page
        gallery = source_page is not None or self.gallery is not None
        self.update_sharing()
        self.plant_facts.set_visible(self.depth == 2 and not gallery)
        self.tools.set_visible(not gallery)
        self.back.set_visible(gallery or self.depth > 0)
        for control in (self.settings, self.about, self.hint):
            control.set_visible(not gallery and self.depth == 0)
        title = self.parents[-1][0] if self.depth else self.labels["photoLibrary" if gallery else "title"]
        if self.gallery:
            title = self.gallery.name + " · " + self.labels[self.gallery.screen]
        self.heading.set_text(title)
        self.heading.set_tooltip_text(self.heading.get_text())
        self.photo_term = ""
        self.photo_search.set_text("")
        self.show_files(gallery or self.depth == 2)

    def search_library(self, *_):
        if self.library_page is not None and not self.pending and self.photo_term != self.photo_search.get_text().strip():
            self.filter_files()

    def show_files(self, enabled):
        library = self.library_page is not None
        self.care_box.set_visible(not enabled and self.depth == 2)
        self.browsing_files = enabled
        self.file_bar.set_visible(enabled)
        self.files.set_visible(self.depth == 2 and not library and not self.gallery)
        self.photo_search.set_visible(library)
        self.import_photo.set_visible(enabled and (not library or not self.photo_target))
        self.choose_photo.set_visible(enabled and not library)
        for control in (self.photos_only, self.photos_label):
            control.set_visible(enabled and not library and not self.gallery)
        if not enabled:
            self.photos_only.set_active(False)
        self.files.set_label(self.labels["journal" if enabled else "filesTab"])
        self.input_line.set_visible(not enabled and self.depth != 1)
        self.name.set_visible(self.input_line.get_visible())
        self.attach.set_visible(not enabled and self.depth == 2)
        self.selection.set_visible(self.attach.get_visible() and bool(self.entry_files))

    def toggle_files(self, *_):
        self.show_files(not self.browsing_files)
        self.filter_files()

    def filter_files(self, switch=None, *_):
        if switch and not self.browsing_files:
            return
        self.clear_rows()
        self.page = 1
        self.has_next = False
        self.run(1)

    def show_stock_balance(self):
        value = amount(self.labels, self.stock_item, self.stock_item["balance"])
        self.stock_balance.set_text(f'{self.labels["balance"]} · {value}')
        self.heading.set_text(self.stock_item["name"])
        self.heading.set_tooltip_text(self.stock_item["name"])
        self.stock_bar.show_item(self.stock_item)

    def open_row(self, _, row):
        if self.pending or self.browsing_files or self.batch.toggle.get_active():
            return
        if self.depth == 2:
            WorkspaceWindow(self, "entryReview", row.record["id"]).present()
            return
        if self.site_page is not None:
            if self.stock_item is None and self.stock_bar.last != self.stock_bar.criteria():
                self.stock_bar.reload()
                return
            if self.stock_item is None:
                self.item_page = self.page
                self.stock_item = row.record
                self.show_page(1)
            return
        if self.hosting and self.depth == 0:
            self.show_sharing(site=(row.record["name"], row.record["id"]))
            return
        if self.depth == 1:
            self.set_plant_context(row.record)
        self.parents.append((row.record.get("name") or row.record["strain"], row.record["id"], self.page))
        self.show_page(1)

    def go_back(self, *_):
        if self.pending:
            return
        if self.library_page is not None:
            page = self.library_page
            self.set_library(None)
            self.clear_rows()
            self.run(page)
        elif self.gallery:
            gallery, self.gallery = self.gallery, None
            self.show_page(gallery.page)
            gallery.source.present()
            if gallery.location:
                gallery.source.load(gallery.source.current)
            else:
                gallery.source.load(gallery.source.page)
        elif self.stock_item is not None:
            self.stock_item = None
            self.stock_movement_count = None
            self.show_page(self.item_page)
        elif self.site_page is not None:
            page, self.site_page = self.site_page, None
            self.show_page(page)
        elif self.depth == 1 and self.dashboard.location is not None:
            self.dashboard.leave_location()
        elif self.parents:
            self.show_page(self.parents.pop()[2])

    def set_entry_files(self, files):
        self.entry_files = files
        while child := self.file_rows.get_first_child():
            self.file_rows.remove(child)
        for index, (name, _) in enumerate(files):
            row = Gtk.Box(spacing=8)
            row.append(Gtk.Label(label=name, tooltip_text=name, xalign=0, hexpand=True,
                                 ellipsize=Pango.EllipsizeMode.MIDDLE))
            hint = f'{self.labels["entryRemoveFile"]} · {name}'
            remove = Gtk.Button(icon_name="window-close-symbolic", tooltip_text=hint, css_classes=["flat"])
            remove.update_property([Gtk.AccessibleProperty.LABEL], [hint])
            remove.connect("clicked", self.remove_entry_file, index)
            row.append(remove)
            self.file_rows.append(row)
        self.selection.set_visible(self.attach.get_visible() and bool(files))

    def remove_entry_file(self, _, index):
        if not self.pending:
            self.set_entry_files(self.entry_files[:index] + self.entry_files[index + 1:])
            self.status.set_text("")

    def pick_photo(self, button):
        if button == self.import_photo:
            pick_media(self, "importPhoto", lambda path: self.run(1, import_path=path))
        else:
            pick_media(self, "entryAddFiles", self.add_entry_files, pdf=True, multiple=True)

    def add_entry_files(self, paths):
        if self.pending or self.closed:
            return
        self.pending = threading.Event()
        self.set_busy(True)
        self.status.set_text(self.labels["busy"])
        job = self.worker.submit(read_entry_files, paths, self.entry_files, self.pending)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish_entry_files, future))

    def finish_entry_files(self, future):
        if self.closed:
            return False
        try:
            files, error = future.result()
        except (OSError, ValueError):
            files, error = None, "entryFilesInvalid"
        if self.pending.is_set():
            error = "cancelled"
        self.pending = None
        if not error:
            self.set_entry_files(files)
        self.status.set_text(self.labels[error] if error else "")
        self.set_busy(False)
        return False

    def close_window(self, *_):
        self.closed = True
        if self.pending:
            self.pending.set()
        self.alerts.stop()
        self.alerts.disconnect_actions()
        for handler in self.palette_handlers:
            Gtk.Settings.get_default().disconnect(handler)
        self.palette_handlers.clear()
        Gtk.StyleContext.remove_provider_for_display(self.get_display(), self.palette_css)
        self.backup_cancelled.set()
        if self.control_timer:
            GLib.source_remove(self.control_timer)
            self.control_timer = None
        if self.backup_timer:
            GLib.source_remove(self.backup_timer)
            self.backup_timer = None
        self.worker.submit(self.sharing.stop)
        self.worker.shutdown(wait=False)
        return False

    def edit_plant(self, plant=None):
        if not self.pending:
            self.editor = PlantEditor(self, plant)
            self.editor.present()

    def create(self, *_):
        if self.pending:
            self.pending.set()
        elif self.depth == 1:
            self.edit_plant()
        elif self.depth == 2 and self.active_care not in self.care_keys:
            self.care_kind.grab_focus()
        else:
            self.run(self.page, self.name.get_text())

    def run(self, page, name=None, export=None, refresh_context=False, *, import_path=None, link=None, notice=None,
            keep_selection=False):
        if self.pending or self.closed:
            return
        if (page == self.page and not keep_selection) or self.dashboard.last != self.dashboard.criteria():
            self.batch.toggle.set_active(False)
        self.pending = threading.Event()
        self.set_busy(True)
        self.status_line.remove_css_class("stock-empty")
        self.status_line.remove_css_class("file-empty")
        self.journal_empty.set_visible(False)
        self.photo_empty.set_visible(False)
        self.status_icon.set_visible(False)
        self.status.set_text(self.labels["busy"])
        if self.stock_item is not None:
            if name is None:
                request = dict(operation="workspace", screen="stockMovements", id=self.stock_item["id"], page=page)
            else:
                kind = ("receipt", "issue")[self.direction.get_selected()]
                request = {"operation": "recordMovement", "itemId": self.stock_item["id"], "kind": kind, "quantity": name}
        elif self.site_page is not None:
            if name is None:
                request = self.stock_bar.request(page)
            else:
                request = {"operation": "createItem", "name": name, "unit": self.units[self.unit.get_selected()],
                           "decimals": self.decimals.get_selected()}
        elif export is not None:
            request = {"operation": "exportDocument", "id": export}
        elif import_path:
            request = dict(operation="addPhoto", name=import_path.name, **self.photo_target)
        elif link:
            request = dict(operation="attachPhoto", documentId=link, **self.photo_target)
        elif self.library_page is not None:
            self.photo_term = self.photo_search.get_text().strip()
            request = dict(operation="photoLibrary", page=page, search=self.photo_term, **self.photo_target)
        elif self.browsing_files:
            request = dict(operation="listDocuments", page=page, **self.photo_target,
                           photosOnly=bool(self.gallery) or self.photos_only.get_active())
        elif self.depth == 0:
            request = ({"operation": "createSite", "name": name} if name is not None
                       else {"operation": "listSites", "page": page})
        elif self.depth == 1:
            request = self.dashboard.request(page)
        else:
            plant_id = self.parents[-1][1]
            request = ({"operation": "addEntry", "plantId": plant_id, "note": name} if name is not None
                       else {"operation": "listEntries", "plantId": plant_id, "page": page})
            if name is not None and self.active_care != "localNote":
                key = self.active_care
                care = dict(requestId=self.care_id, kind=key, title=self.labels[key], detail=self.care_detail.get_text())
                care["supplies"] = [row.data() for row in self.supplies]
                request["care"] = care
        if refresh_context and self.depth == 2:
            lookup = dict(operation="getPlant", plantId=self.parents[-1][1])
            cancelled = self.pending

            def load_context():
                context = self.engine.execute(lookup, cancelled)
                if context.get("error"):
                    return context
                return self.engine.execute(request, cancelled) | {"latestRecord": context["data"][0]}

            job = self.worker.submit(load_context)
        elif request["operation"] == "addEntry" and self.entry_files:
            job = self.worker.submit(self.engine.execute, request, self.pending, files=self.entry_files)
        else:
            job = self.worker.submit(self.engine.execute, request, self.pending, import_path)
        # A continuously animating spinner can starve an idle-priority completion.
        job.add_done_callback(lambda future: GLib.idle_add(
            self.finish, future, page, request["operation"], notice, priority=GLib.PRIORITY_DEFAULT))

    def finish(self, future, page, operation, notice):
        if self.closed:
            return False
        self.pending = None
        try:
            result = future.result()
        except (OSError, ValueError):
            result = {"error": "storageUnavailable"}
        error = result.get("error")
        if operation == "listItems" and self.stock_bar.last != self.stock_bar.criteria():
            self.run(1)
            return False
        if operation == "photoLibrary" and self.photo_term != self.photo_search.get_text().strip():
            self.filter_files()
            return False
        if error:
            self.status.set_text(self.labels.get(error, self.labels["storageUnavailable"]))
        elif result["data"] and "file" in result["data"][0]:
            self.status.set_text("")
            save_copy(self, self.status, result["data"][0]["file"])
        elif operation in ("addPhoto", "attachPhoto"):
            if operation == "attachPhoto":
                self.set_library(None)
                self.clear_rows()
            elif self.library_page is not None:
                self.photo_term = ""
                self.photo_search.set_text("")
            self.run(1, notice="photoLinked" if operation == "attachPhoto" else "photoImported")
            return False
        elif result["status"] == 201:
            self.reset_care()
            self.name.set_text("")
            self.set_entry_files([])
            if operation == "createItem" and (self.stock_bar.low.get_active() or self.stock_bar.search.get_text()):
                self.stock_bar.search.set_text(result["data"][0]["name"])
                self.stock_bar.low.set_active(False)
            self.run(1 if self.depth or self.site_page is not None else self.page)
            return False
        else:
            if operation == "workspace" and self.stock_item:
                snapshot = result["stockSnapshot"]
                # New entries shift every offset, even when their net balance is zero.
                if page > 1 and snapshot["movementCount"] != self.stock_movement_count:
                    self.run(1)
                    return False
                self.stock_movement_count = snapshot["movementCount"]
                if snapshot["item"] != self.stock_item:
                    self.stock_item = snapshot["item"]
                    self.show_stock_balance()
                result["data"] = result["panel"]["rows"]
            if operation in ("listItems", "listDocuments", "photoLibrary", "listEntries") and page > 1 and not result["data"]:
                self.run(page - 1)
                return False
            if self.depth == 1 and not self.browsing_files:
                if self.dashboard.last != self.dashboard.criteria():
                    self.run(1)
                    return False
                self.stage_options = result.get("stageOptions")
                self.dashboard.show_counts(result["plantCounts"])
                if not result["data"] and page > 1:
                    self.run(page - 1)
                    return False
            if latest := result.get("latestRecord"):
                self.set_plant_context(latest)
            self.page = page
            self.has_next = result["hasNext"]
            if self.depth == 2 and not self.browsing_files:
                self.load_care_items(result)
            with self.sites.handler_block(self.batch.selection_handler):
                self.clear_rows()
                if operation == "listPlants" and self.dashboard.last["gallery"]:
                    self.dashboard.group_rows(result["data"])
                elif operation == "listEntries":
                    for row in journal_rows(result["data"], self.labels):
                        self.sites.append(row)
                    if not result["data"]:
                        self.status_line.add_css_class("file-empty")
                        self.journal_empty.set_visible(True)
                    self.list_scroll.get_vadjustment().set_value(0)
                elif self.photo_mode:
                    for item in result["data"]:
                        self.photos.add_photo(item)
                    self.photo_scroll.get_vadjustment().set_value(0)
                else:
                    for item in result["data"]:
                        self.add_row(item)
            if self.batch.toggle.get_active():
                self.batch.restore_page()
            empty = ("empty", "emptyPlants", "emptyJournal")[self.depth]
            if self.depth == 1 and not self.browsing_files and result["plantCounts"]["total"]:
                empty = "noMatches"
            if self.site_page is not None and not result["data"]:
                self.status_line.add_css_class("stock-empty")
                self.status_icon.set_visible(True)
                empty = "emptyMovements" if self.stock_item else "emptyStock"
                if not self.stock_item and any(self.stock_bar.criteria().values()):
                    empty = "emptyWorkspace"
            if self.browsing_files:
                empty = "noPhotos" if self.photos_only.get_active() else "filesEmpty"
                if self.gallery:
                    empty = "noLocationPhotos" if self.gallery.location else "noStrainPhotos"
                if self.library_page is not None:
                    empty = "noAvailablePhotos" if self.photo_target else "emptyLibrary"
                    if self.gallery:
                        empty = "noAvailableLocationPhotos" if self.gallery.location else "noAvailableStrainPhotos"
                    if self.photo_term:
                        empty = "noMatchingPhotos"
                if self.photo_mode and not result["data"]:
                    self.status_line.add_css_class("file-empty")
                    self.photo_empty.set_visible(True)
                hint = notice
                if not result["data"]:
                    hint = empty
                elif not hint and self.library_page is not None and self.photo_target:
                    hint = "choosePhoto"
                elif not hint and not self.photo_mode:
                    hint = "exportHint"
                self.status.set_text(self.labels[hint] if hint else "")
            else:
                self.status.set_text("" if result["data"] else self.labels[empty])
        self.set_busy(False)
        return False

    def clear_rows(self):
        self.dashboard.strips.clear()
        self.photos.clear()
        while row := self.sites.get_row_at_index(0):
            self.sites.remove(row)

    def populate_plant(self, row, item, *, grouped):
        row.record = item
        row.suggestion = ReadingSuggestionButton(self) if item.get("readingSuggestion") else None
        if row.suggestion:
            row.suggestion.show_for(item)
        content, row.edit, row.arrow = plant_row(item, self.labels, self.edit_plant, grouped, row.suggestion)
        row.set_child(content)

    def add_row(self, item):
        row = Gtk.ListBoxRow(activatable=not self.browsing_files and self.stock_item is None)
        row.record = item
        if self.site_page is not None:
            content = ledger_entry(self.labels, item) if self.stock_item else local_item(self, item)
            row.set_child(content)
        elif self.browsing_files:
            box = Gtk.Box(spacing=8, margin_top=6, margin_bottom=6)
            name = FileExplorer.file_label(item)
            box.append(Gtk.Label(label=name, xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.MIDDLE,
                                 tooltip_text=name))
            save = Gtk.Button(label=self.labels["export"], valign=Gtk.Align.CENTER)
            save.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["export"] + " · " + name])
            save.connect("clicked", lambda _: self.run(self.page, export=item["id"]))
            box.append(save)
            row.set_child(box)
        elif self.depth == 1:
            self.populate_plant(row, item, grouped=False)
        else:
            row.set_child(Gtk.Label(label=item["name"], xalign=0, wrap=True, margin_top=12, margin_bottom=12,
                                    margin_start=10, margin_end=10, css_classes=["heading"]))
        self.sites.append(row)

    def set_busy(self, busy):
        key = ("create", "addPlant", "addEntry")[self.depth]
        if self.site_page is not None:
            key = "moveStock" if self.stock_item else "createItem"
        self.dashboard.back_to_groups.set_sensitive(not busy)
        self.dashboard.all_strains.set_sensitive(not busy)
        self.batch.toggle.set_sensitive(not busy)
        self.batch.set_sensitive(not busy)
        self.care_box.set_sensitive(not busy)
        self.stock_options.set_sensitive(not busy)
        self.stock_bar.shortcuts.set_sensitive(not busy)
        self.stock_bar.summary.set_sensitive(not busy)
        self.direction.set_sensitive(not busy)
        grid = self.photo_mode
        self.sites.set_visible(not self.journal_empty.get_visible())
        self.list_scroll.set_visible(not grid)
        self.photo_scroll.set_visible(grid)
        self.photo_icon.set_visible(grid)
        self.photo_refresh.set_visible(grid)
        self.photo_spinner.set_visible(grid and busy)
        self.photo_spinner.set_spinning(grid and busy)
        self.pages.set_visible(not grid or self.page > 1 or self.has_next)
        self.pages.set_halign(Gtk.Align.END if grid else Gtk.Align.FILL)
        self.buttons[1].set_visible(not grid)
        self.photo_page.set_visible(grid)
        self.photo_page.set_text(str(self.page))
        for control in (self.files, self.photos_only, self.import_photo, self.choose_photo, self.photos, self.photo_refresh):
            control.set_sensitive(not busy)
        self.action.set_visible((not self.browsing_files and not self.batch.toggle.get_active())
                                or (busy and self.library_page is None))
        self.form.set_visible(self.site_page is None and (not self.browsing_files or self.action.get_visible()))
        self.action.set_label(self.labels["cancel" if busy else key])
        for control in (self.name, self.back, self.sites, self.attach, self.selection, self.settings, self.share,
                        self.tools, self.workspace, self.plant_pot, self.plant_suggestion, self.buttons[1]):
            control.set_sensitive(not busy)
        self.buttons[0].set_sensitive(not busy and self.page > 1)
        self.buttons[2].set_sensitive(not busy and self.has_next)


def activate(app):
    if app.get_active_window():
        app.get_active_window().present()
        return
    arch = "linuxArm64" if platform.machine() == "aarch64" else "linuxX64"
    library = ROOT / "libcanabicultarr.so"
    if not library.is_file():
        library = ROOT / "engine" / "build" / "bin" / arch / "debugShared" / library.name
    directory = Path(GLib.get_user_data_dir()) / "canabicultarr-prototype"
    SitesWindow(app, Engine(library, directory)).present()


if __name__ == "__main__":
    app = Gtk.Application(application_id="app.canabicultarr.prototype")
    app.connect("activate", activate)
    raise SystemExit(app.run())

"""Exercise the GTK widgets with a real library and an isolated profile."""

import base64
import os
import subprocess
import sys
import tempfile
import threading
import time
from datetime import date, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

# When a package is under test, exercise its modules alongside its engine.
packaged = Path(sys.argv[1]).resolve().parent / "linux"
sys.path.insert(0, str(packaged if packaged.is_dir() else Path(__file__).resolve().parents[1] / "linux"))
from sites import GLib, Gtk, BackupWindow, ConnectionWindow, Engine, SitesWindow
from connection import ConnectedDirectoryPicker, ConnectedPlantPicker, timestamp
from gi.repository import Gio
from schedule import STAGES, ScheduleWindow, days_late, reminder_time, stage_deadline, suggested_time
from sensors import SensorWindow
from appearance import AboutWindow, restore_theme
from display_locale import display_date, display_number, startup_language, weekday
from image_tools import ImageToolsWindow, PhotoPreview
from file_explorer import FileExplorer
from workspace import WorkspaceWindow, workspace_url


def widgets_in(widget):
    yield widget
    for child in widget:
        yield from widgets_in(child)


def labels_in(widget):
    return (child.get_text() for child in widgets_in(widget) if isinstance(child, Gtk.Label))


def check_journal_photo(row):
    assert row.record["attachmentCount"] == 2
    assert any(isinstance(child, Gtk.Picture) and child.get_paintable() is not None for child in widgets_in(row))


def select_product(window):
    window.care_item.set_selected(1)
    deadline = time.monotonic() + 3
    while window.care_item.get_selected() != 0:
        if time.monotonic() > deadline:
            raise TimeoutError("Product selector did not reset")
        GLib.MainContext.default().iteration(False)


def wait(window):
    deadline = time.monotonic() + 10
    context = GLib.MainContext.default()
    while window.pending:
        if time.monotonic() > deadline:
            raise TimeoutError("Worker did not finish")
        context.iteration(False)
        time.sleep(0.005)


def import_photo(window, path):
    import_media(window, window.import_photo, path)


def import_media(window, button, path):
    with patch.object(Gtk.FileChooserNative, "new") as picker:
        button.emit("clicked")
        chooser = picker.return_value
        chooser.get_file.return_value = Gio.File.new_for_path(str(path))
        chooser.connect.call_args.args[1](chooser, Gtk.ResponseType.ACCEPT)
    wait(window)


def check_explorer(owner, tmp):
    owner.explorer.emit("clicked")
    window = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, FileExplorer))
    wait(window)

    def click(button):
        button.emit("clicked")
        wait(window)

    def save(button, title):
        click(button)
        window.editor.field.set_text(title)
        click(window.editor.confirm)
        assert window.editor is None

    def row(name):
        return next(r for r in window.rows if r.record["name"] == name)

    save(window.new_folder, "Photos")
    save(row("Photos").rename, "Samples")
    click(row("Samples").open)
    assert window.status.get_text() == owner.labels["emptyFolder"]
    sample = Path(tmp) / "notes.pdf"
    sample.write_bytes(b"%PDF-1.4\n%%EOF")
    window.format.set_selected(1)
    wait(window)
    import_media(window, window.import_file, sample)
    assert not window.format.get_selected() and window.status.get_text() == owner.labels["fileImported"]
    click(row(sample.name).move)
    assert not window.move_here.get_sensitive() and window.rows.get_row_at_index(0) is None
    assert window.status.get_text() == owner.labels["noSubfolders"]
    save(window.new_folder, "Notes")
    assert [entry["name"] for entry in window.path] == ["Samples", "Notes"]
    click(window.move_here)
    with patch.object(Gio.AppInfo, "get_default_for_type") as viewer:
        click(row(sample.name).zoom)
        viewer.assert_called_once_with("application/pdf", False)
        files, _ = viewer.return_value.launch.call_args.args
        assert Path(files[0].get_path()).read_bytes() == sample.read_bytes()
        viewer.return_value = None
        click(row(sample.name).zoom)
        assert window.status.get_text() == owner.labels["fileUnavailable"]
    with patch("file_explorer.save_copy") as save_copy:
        click(row(sample.name).export)
        assert base64.b64decode(save_copy.call_args.args[2]["content"]) == sample.read_bytes()
    click(window.up)
    click(row("Notes").delete)
    click(window.editor.confirm)
    assert window.editor.error.get_text() == owner.labels["folderNotEmpty"]
    click(window.editor.cancel)
    click(row("Notes").move)
    assert not row("Notes").open.get_sensitive()
    click(window.root_button)
    click(window.move_here)
    click(row("Samples").delete)
    click(window.editor.cancel)
    click(row("Samples").delete)
    click(window.editor.confirm)
    assert all(r.record["name"] != "Samples" for r in window.rows)
    window.search.set_text("rose.png")
    window.search.emit("activate")
    wait(window)
    click(row("rose.png").zoom)
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.picture.get_paintable() is not None
    preview.dismiss.emit("clicked")
    click(row("rose.png").move)
    click(row("Notes").open)
    click(window.cancel)
    assert window.folder is None and window.search.get_text() == "rose.png" and window.ready
    click(window.select)
    click(window.select_page)
    assert window.selected_ids() == (row("rose.png").record["id"],)
    window.search.set_text("")
    window.search.emit("activate")
    wait(window)
    assert not window.select.get_active() and not window.selected_ids()
    click(window.select)
    click(window.select_page)
    documents = {r.record["id"] for r in window.rows if r.record["operation"] == "document"}
    assert len(documents) >= 2 and set(window.selected_ids()) == documents
    row("rose.png").check.set_active(False)
    selected = documents - {row("rose.png").record["id"]}
    click(window.batch_move)
    click(row("Notes").open)
    click(window.cancel)
    assert window.select.get_active() and set(window.selected_ids()) == selected
    click(window.batch_move)
    save(window.new_folder, "Batch")
    click(window.move_here)
    assert {r.record["id"] for r in window.rows} == selected
    click(window.select)
    click(window.select_page)
    click(window.archive)
    click(window.editor.cancel)
    assert set(window.selected_ids()) == selected
    click(window.archive)
    click(window.editor.confirm)
    assert not window.select.get_active() and not list(window.rows)
    window.filter.set_selected(1)
    wait(window)
    assert not window.import_file.get_visible() and {r.record["id"] for r in window.rows} == selected
    click(window.select)
    click(window.select_page)
    click(window.batch_move)
    click(window.root_button)
    click(window.move_here)
    assert row("Batch").open and row("Notes").open
    click(window.select)
    click(window.select_page)
    click(window.archive)
    click(window.editor.confirm)
    window.filter.set_selected(0)
    wait(window)
    assert {r.record["id"] for r in window.rows if r.record["operation"] == "document"} == documents

    click(row("Batch").open)
    original, replacement = Path(tmp) / "rose.png", Path(tmp) / "daylight.png"
    import_media(window, window.import_file, original)
    old_id = row(original.name).record["id"]
    import_media(window, row(original.name).replace, replacement)
    assert window.status.get_text() == owner.labels["fileReplaced"]
    new_id = row(replacement.name).record["id"]
    assert new_id != old_id and len(list(window.rows)) == 1
    window.search.set_text("daylight")
    window.search.emit("activate")
    wait(window)
    click(row(replacement.name).edit)
    details = window.editor
    assert details.field.get_text() == replacement.name
    details.field.set_text("  ")
    click(details.confirm)
    assert details.error.get_text() == owner.labels["fileTitleInvalid"]
    details.field.set_text("Daylight notes")
    details.description.get_buffer().set_text("x" * 2001)
    click(details.confirm)
    assert details.error.get_text() == owner.labels["fileDescriptionInvalid"]
    details.description.get_buffer().set_text("Morning\nWindow")
    details.confirm.emit("clicked")
    details.confirm.emit("clicked")
    wait(window)
    assert window.editor is None and window.search.get_text() == "daylight"
    saved = row(replacement.name).record
    assert saved["title"] == "Daylight notes" and saved["description"] == "Morning\nWindow"
    assert saved["metadataVersion"] == 1 and window.status.get_text() == owner.labels["fileInfoSaved"]
    click(row(replacement.name).versions)
    assert [(r.record["id"], r.record["version"]) for r in window.rows] == [(new_id, 2), (old_id, 1)]
    assert not window.filters.get_visible() and not window.import_file.get_visible()
    click(row(original.name).zoom)
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.picture.get_paintable() is not None
    preview.dismiss.emit("clicked")
    with patch("file_explorer.save_copy") as save_copy:
        click(row(original.name).export)
        assert base64.b64decode(save_copy.call_args.args[2]["content"]) == original.read_bytes()
    click(window.up)
    assert window.search.get_text() == "daylight" and row(replacement.name).record["id"] == new_id
    click(window.select)
    click(window.select_page)
    click(window.archive)
    click(window.editor.confirm)
    window.filter.set_selected(1)
    wait(window)
    click(row(replacement.name).edit)
    details = window.editor
    assert details.field.get_text() == saved["title"]
    buffer = details.description.get_buffer()
    assert buffer.get_text(*buffer.get_bounds(), False) == saved["description"]
    buffer.set_text("")
    details.field.set_text("Archived picture")
    click(details.confirm)
    changed = row(replacement.name).record
    assert window.archived and changed["title"] == "Archived picture" and not changed["description"]
    click(row(replacement.name).delete)
    click(window.editor.cancel)
    assert row(replacement.name).record["id"] == new_id
    click(row(replacement.name).delete)
    click(window.editor.confirm)
    assert not list(window.rows) and window.status.get_text() == owner.labels["fileDeleted"]
    click(window.reset)
    # Folders stay ahead of the sorted files and count toward the page size.
    for index in range(19):
        created = window.engine.execute(dict(operation="saveFolder", name=str(index), parentId=window.folder),
                                        threading.Event())
        assert created["status"] in (200, 201)
    window.format.set_selected(2)
    wait(window)
    import_media(window, window.import_file, sample)
    assert window.format.get_selected() == 2
    import_media(window, row(sample.name).replace, original)
    assert not window.format.get_selected() and row(original.name)
    import_media(window, window.import_file, sample)
    window.order.set_selected(3)
    wait(window)
    assert list(window.rows)[-1].record["name"] == original.name
    click(window.next)
    assert window.page == 2 and row(sample.name)
    click(window.select)
    click(window.select_page)
    window.format.set_selected(2)
    wait(window)
    assert window.page == 1 and not window.selecting and not window.selected_ids()
    assert len(list(window.rows)) == 20 and list(window.rows)[-1].record["mimeType"] == "application/pdf"
    click(row(sample.name).versions)
    click(window.up)
    assert window.last["format"] == "pdf" and window.last["sort"] == "size"
    click(window.reset)
    assert window.next.get_sensitive() and window.last["sort"] == "newest" and not window.last["format"]
    window.close()


def first_card(window):
    return window.dashboard.strips[0].get_child_at_index(0)


def activate_first(window):
    if window.dashboard.strips:
        window.dashboard.strips[0].emit("child-activated", first_card(window))
    else:
        window.sites.emit("row-activated", window.sites.get_row_at_index(0))
    wait(window)


def check_plant_batch_pages(window, local, site):
    def page(button):
        window.buttons[button].emit("clicked")
        wait(window)
        assert window.batch.toggle.get_active() and not window.action.get_visible()

    local("createPlant", siteId=site, strain="Across pages", quantity=50)
    local("createPlant", siteId=site, strain="Across pages")
    window.dashboard.search.set_text("Across pages")
    window.dashboard.search.emit("activate")
    wait(window)
    strip, = window.dashboard.strips
    assert len(list(strip)) == 10 and strip.more and first_card(window).record["locationTotal"] == 51
    window.batch.toggle.set_active(True)
    window.batch.all.emit("clicked")
    assert len(window.batch.selected) == 10 and not strip.more.is_sensitive()
    window.batch.toggle.set_active(False)
    strip.more.emit("clicked")
    wait(window)
    assert window.dashboard.location == {"room": None, "zone": None}
    assert not window.dashboard.strips and window.dashboard.search.get_text() == "Across pages"
    window.dashboard.back_to_groups.emit("clicked")
    wait(window)
    assert window.dashboard.location is None
    window.dashboard.strips[0].more.emit("clicked")
    wait(window)
    window.batch.toggle.set_active(True)
    window.batch.all.emit("clicked")
    first = {row.record["id"] for row in window.sites.get_selected_rows()}
    assert len(first) == 20
    page(2)
    assert not window.sites.get_selected_rows() and window.batch.operations.is_sensitive()
    window.batch.all.emit("clicked")
    second = {row.record["id"] for row in window.sites.get_selected_rows()}
    assert len(first | second) == 40
    page(2)
    window.batch.all.emit("clicked")
    assert not window.sites.get_selected_rows()
    assert window.status.get_text() == window.labels["batchPlantLimit"]
    picked = window.sites.get_row_at_index(0)
    window.sites.select_row(picked)
    selected = first | second | {picked.record["id"]}
    page(0)
    assert {row.record["id"] for row in window.sites.get_selected_rows()} == second
    window.batch.operations.get_first_child().emit("clicked")
    dialog = window.batch.dialog
    assert set(dialog.selection) == selected
    dialog.room.set_text("Batch room")
    dialog.save.emit("clicked")
    wait(dialog)
    wait(window)
    assert not window.batch.toggle.get_active()
    assert all(local("getPlant", plantId=key)[0]["room"] == "Batch room"
               for key in (next(iter(first)), next(iter(second)), picked.record["id"]))
    window.batch.toggle.set_active(True)
    window.batch.all.emit("clicked")
    window.dashboard.clear()
    wait(window)
    assert not window.batch.toggle.get_active() and not window.batch.selected


def check_strain_scope(window, local, site):
    local("createPlant", siteId=site, strain="Across pages extra")
    window.strains.emit("clicked")
    catalog = window.catalog
    wait(catalog)
    catalog.search.set_text("Across pages")
    catalog.search.emit("activate")
    wait(catalog)
    assert catalog.total.get_text().endswith("2")
    for order, newest in (("recent", True), ("oldest", False)):
        catalog.order.set_selected(catalog.sorts.index(order))
        wait(catalog)
        dates = [row.record["createdAt"] for row in catalog.rows]
        assert len(dates) == 2 and dates == sorted(dates, reverse=newest)
    match = next(row for row in catalog.rows if row.record["name"] == "Across pages")
    catalog.rows.emit("row-activated", match)
    assert catalog.view_plants.get_visible()
    catalog.view_plants.emit("clicked")
    wait(window)
    dashboard = window.dashboard
    assert dashboard.strain_scope.get_visible() and dashboard.values["all"].get_text() == "51"
    activate_first(window)
    assert window.current_plant["strainId"] == match.record["id"]
    window.strains.emit("clicked")
    wait(window.catalog)
    window.catalog.view_plants.emit("clicked")
    wait(window)
    assert window.depth == 1 and dashboard.strain_id == match.record["id"]
    dashboard.all_strains.emit("clicked")
    wait(window)
    assert not dashboard.strain_scope.get_visible() and int(dashboard.values["all"].get_text()) > 51


def check_strain_batch(window, catalog):
    for name in ("Batch Amber", "Batch Blue"):
        window.engine.execute(dict(operation="saveStrain", name=name,
                                   traits=dict(seedType="regular", notes=name, isF1=True)), threading.Event())
    catalog.search.set_text("Batch")
    catalog.search.emit("activate")
    wait(catalog)
    catalog.toggle.set_active(True)
    catalog.select_page.emit("clicked")
    assert len(catalog.rows.get_selected_rows()) == 2 and catalog.edit_batch.get_sensitive()
    catalog.select_page.emit("clicked")
    assert not catalog.rows.get_selected_rows() and not catalog.edit_batch.get_sensitive()
    catalog.select_page.emit("clicked")
    catalog.edit_batch.emit("clicked")
    fields = catalog.batch_fields
    fields["aroma"].set_text("  ")
    assert not catalog.batch_save.get_sensitive() and "strain" not in fields and "notes" not in fields
    fields["seedType"].set_selected(1)
    catalog.batch_cancel.emit("clicked")
    assert len(catalog.rows.get_selected_rows()) == 2
    catalog.edit_batch.emit("clicked")
    assert fields["seedType"].get_selected() == 0
    fields["seedType"].set_selected(1)
    fields["isF1"].set_selected(2)
    fields["isTriploid"].set_selected(1)
    fields["aroma"].set_text("  Fresh  ")
    assert catalog.batch_save.is_sensitive()
    catalog.batch_save.emit("clicked")
    assert not catalog.batch_save.is_sensitive()
    wait(catalog)
    wait(window)
    assert catalog.term == "Batch" and not catalog.toggle.get_active()
    assert catalog.status.get_text() == window.labels["strainsSaved"]
    for row in catalog.rows:
        traits = row.record["traits"]
        assert traits["isTriploid"] and not traits["isF1"] and not traits.get("seedType")
        assert traits["notes"] == row.record["name"] and traits["aroma"] == "Fresh"
    catalog.toggle.set_active(True)
    catalog.select_page.emit("clicked")
    catalog.search.set_text("Batch Amber")
    catalog.search.emit("activate")
    wait(catalog)
    assert not catalog.toggle.get_active() and not catalog.rows.get_selected_rows()


def check_strain_photos(window, source, existing):
    window.strains.emit("clicked")
    catalog = window.catalog
    wait(catalog)
    check_strain_batch(window, catalog)
    catalog.search.set_text("No match")
    catalog.search.emit("activate")
    assert catalog.search.is_sensitive() and not catalog.rows.is_sensitive()
    catalog.search.set_text("Rose")
    wait(catalog)
    assert catalog.term == "Rose" and catalog.rows.is_sensitive()
    rose = catalog.rows.get_row_at_index(0)
    rose.get_child().get_last_child().emit("clicked")
    wait(window)
    assert window.status.get_text() == window.labels["noStrainPhotos"]
    assert window.choose_photo.is_visible() and not window.photos_only.is_visible()
    import_photo(window, source)
    direct = window.photos.get_child_at_index(0)
    assert direct.record["name"] == source.name and direct.zoom.get_sensitive()
    with patch("sites.save_copy") as save:
        direct.export.emit("clicked")
        wait(window)
        assert base64.b64decode(save.call_args.args[2]["content"]) == source.read_bytes()
    window.choose_photo.emit("clicked")
    wait(window)
    window.photo_search.set_text(existing["name"])
    window.photo_search.emit("activate")
    wait(window)
    window.photos.get_child_at_index(0).zoom.emit("clicked")
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.link.get_label() == window.labels["linkStrainPhoto"] and preview.link.get_sensitive()
    preview.link.emit("clicked")
    wait(window)
    assert window.status.get_text() == window.labels["photoLinked"]
    assert {row.record["id"] for row in window.photos} == {existing["id"], direct.record["id"]}
    window.back.emit("clicked")
    wait(window)
    wait(catalog)
    assert catalog.get_visible() and catalog.search.get_text() == "Rose"
    current = catalog.rows.get_row_at_index(0).record
    assert current["id"] == rose.record["id"] and current["cover"]
    catalog.close()
    return direct.record["id"]


def check_location_photos(window, source):
    window.workspace.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(dialog)

    def visit(screen):
        row = next(item for item in dialog.rows if item.record["screen"] == screen)
        subject = dialog.subject.get_text()
        dialog.rows.emit("row-activated", row)
        if screen.endswith("Photos"):
            wait(window)
            assert not dialog.get_visible() and subject in window.heading.get_text()
            assert window.labels[screen] in window.heading.get_text()
            assert window.status.get_text() == window.labels["noLocationPhotos"]
        else:
            wait(dialog)
            assert dialog.current["screen"] == screen

    def back(screen):
        window.back.emit("clicked")
        wait(window)
        wait(dialog)
        assert dialog.get_visible() and dialog.current["screen"] == screen

    visit("locations")
    visit("sitePhotos")
    import_photo(window, source)
    direct = window.photos.get_child_at_index(0)
    assert direct.zoom.get_sensitive()
    with patch("sites.save_copy") as save:
        direct.export.emit("clicked")
        wait(window)
        assert base64.b64decode(save.call_args.args[2]["content"]) == source.read_bytes()
    alternate = source.with_name("east-wing.png")
    alternate.write_bytes(source.read_bytes())
    import_photo(window, alternate)
    second = next(item.record["id"] for item in window.photos if item.record["name"] == alternate.name)
    back("locations")

    def cover():
        return next(item.record for item in dialog.rows if item.record["label"] == "serverCurrentCover")

    assert cover()["id"] == direct.record["id"]
    visit("locationCovers")
    visit("locationCover")
    candidate = next(item for item in dialog.rows if item.record["id"] == second)
    dialog.rows.emit("row-activated", candidate)
    wait(dialog)
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    preview.close()
    assert dialog.current["screen"] == "locationCover"
    dialog.fields["confirm"][1].set_active(True)
    dialog.save.emit("clicked")
    wait(dialog)
    assert dialog.current["screen"] == "locations" and cover()["id"] == second
    visit("room")
    visit("roomPhotos")
    back("room")
    visit("zone")
    visit("zonePhotos")
    window.choose_photo.emit("clicked")
    wait(window)
    window.photo_search.set_text(source.name)
    window.photo_search.emit("activate")
    wait(window)
    window.photos.get_child_at_index(0).zoom.emit("clicked")
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.link.get_label() == window.labels["linkLocationPhoto"]
    preview.link.emit("clicked")
    wait(window)
    assert window.photos.get_child_at_index(0).record["id"] == direct.record["id"]
    back("zone")
    dialog.close()
    wait(window)


def schedule(window, view):
    button = window.schedule_buttons[view]
    assert button.is_visible()
    button.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, ScheduleWindow))
    wait(dialog)
    return dialog


def check_site_alerts(owner, agenda, site_id, due):
    agenda.close()
    wait(owner)
    for enabled in (False, True):
        dialog = WorkspaceWindow(owner, "site", site_id)
        dialog.present()
        wait(dialog)
        if not enabled:
            for screen in ("localRetention", "purgeLocalReadings"):
                target = next(row for row in dialog.rows if row.record["screen"] == screen)
                dialog.rows.emit("row-activated", target)
                wait(dialog)
            assert not dialog.save.get_visible()
            assert any(row.record["label"] == "nothingToPurge" for row in dialog.rows)
            for _ in range(2):
                dialog.back.emit("clicked")
                wait(dialog)
        row = next(row for row in dialog.rows if row.record["screen"] == "siteNotifications")
        dialog.rows.emit("row-activated", row)
        wait(dialog)
        manual = dialog.fields["manual"][1]
        assert manual.get_active() != enabled and dialog.fields["cycle"][1].get_active()
        manual.set_active(enabled)
        dialog.save.emit("clicked")
        wait(dialog)
        wait(owner.alerts)
        assert dialog.current["screen"] == "site"
        assert owner.alerts.deadline == (due if enabled else None)
        assert bool(owner.alerts.timer) == enabled
        dialog.close()
        wait(owner)
        wait(owner.alerts)
        agenda = schedule(owner, "agenda")
        assert agenda.alert_toggle.get_active()
        assert agenda.rows.get_row_at_index(0).get_child().get_first_child().get_text() == "Observation"
        if not enabled:
            agenda.close()
            wait(owner)
    return agenda


def check_notification_service(alerts, agenda):
    # A private bus keeps this test away from any real desktop notification service.
    name = "org.freedesktop.Notifications"
    interface = Gio.DBusNodeInfo.new_for_xml(f"""<node><interface name="{name}"><method name="Notify">
        <arg type="s"/><arg type="u"/><arg type="s"/><arg type="s"/><arg type="s"/>
        <arg type="as"/><arg type="a{{sv}}"/><arg type="i"/><arg type="u" direction="out"/>
        </method>
        <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
        <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
        </interface></node>""")
    requests = []

    def receive(connection, sender, path, service, method, params, invocation):
        requests.append((params.unpack(), invocation))

    def until(condition):
        deadline = time.monotonic() + 5
        while not condition():
            if time.monotonic() > deadline:
                raise TimeoutError("Notification service did not respond")
            GLib.MainContext.default().iteration(False)
            time.sleep(0.005)

    with subprocess.Popen(["dbus-daemon", "--session", "--nofork", "--print-address=1"],
                          stdout=subprocess.PIPE, text=True) as daemon:
        try:
            flags = Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION
            address = daemon.stdout.readline().strip()
            bus = Gio.DBusConnection.new_for_address_sync(address, flags, None, None)
            bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName",
                          GLib.Variant("(su)", (name, 0)), None, Gio.DBusCallFlags.NONE, 3000, None)
            bus.register_object("/org/freedesktop/Notifications", interface.interfaces[0], receive)
            app = SimpleNamespace(get_dbus_connection=lambda: bus)
            with patch.object(alerts.owner, "get_application", return_value=app), patch.object(
                    alerts, "sent", wraps=alerts.sent) as sent:
                def request():
                    count = len(requests)
                    alerts.notify()
                    until(lambda: len(requests) == count + 1)
                    return requests[-1]

                def deliver(identifier):
                    _, reply = request()
                    reply.return_value(GLib.Variant("(u)", (identifier,)))
                    until(lambda: sent.call_count == len(requests))

                def invoke(identifier, action="default", connection=bus):
                    connection.emit_signal(None, "/org/freedesktop/Notifications", name, "ActionInvoked",
                                           GLib.Variant("(us)", (identifier, action)))

                def windows():
                    return [win for win in Gtk.Window.list_toplevels()
                            if isinstance(win, ScheduleWindow) and win.get_visible()]

                values, reply = request()
                labels = alerts.owner.labels
                assert values[3:5] == (labels["agenda"], labels["localAlertBody"])
                assert values[5] == ["default", labels["agenda"]]
                reply.return_dbus_error(name + ".Failed", "Unavailable")
                until(lambda: sent.call_count == 1)
                assert alerts.problem == "localAlertsError"
                deliver(1)
                assert alerts.problem is None

                # Unrelated signals, including a matching ID from another sender, cannot navigate.
                agenda.close()
                other = Gio.DBusConnection.new_for_address_sync(address, flags, None, None)
                invoke(1, connection=other)
                other.close_sync(None)
                invoke(99)
                invoke(1, "other")
                deliver(2)
                assert not windows()
                invoke(1)
                until(lambda: len(windows()) == 1)
                agenda, = windows()
                wait(agenda)
                assert agenda.view == "agenda" and agenda.plant_id is None
                assert agenda.rows.get_row_at_index(0) is not None

                agenda.choose_day(date.today())
                wait(agenda)
                agenda.history.set_active(True)
                wait(agenda)
                invoke(1)
                deliver(3)
                assert agenda.day is not None
                invoke(2)
                until(lambda: agenda.day is None)
                wait(agenda)
                assert windows() == [agenda] and agenda.planned.get_active()

                # An alert should bring an unsaved edit forward without losing its contents.
                actions = agenda.rows.get_row_at_index(0).get_child().get_last_child()
                actions.get_first_child().emit("clicked")
                editor = agenda.editor
                fields = editor.get_child().get_first_child()
                fields.name.set_text("Unfinished edit")
                with patch.object(editor, "present", wraps=editor.present) as present:
                    invoke(3)
                    until(lambda: present.called)
                assert fields.name.get_text() == "Unfinished edit" and windows() == [agenda]
                editor.close()

                deliver(4)
                bus.emit_signal(None, "/org/freedesktop/Notifications", name, "NotificationClosed",
                                GLib.Variant("(uu)", (4, 2)))
                invoke(4)
                agenda.choose_day(date.today())
                wait(agenda)
                deliver(5)
                assert agenda.day is not None
                _, reply = request()
                alerts.set_enabled(False)
                alerts.set_enabled(True)
                wait(alerts)
                invoke(5)
                reply.return_dbus_error(name + ".Failed", "Late failure")
                until(lambda: sent.call_count == len(requests))
                assert alerts.problem is None and agenda.day is not None
                agenda.clear_filter()
                wait(agenda)
            bus.close_sync(None)
            return agenda
        finally:
            daemon.terminate()


def check_custom_palette(about):
    from custom_palette import DEFAULT_COLORS, PaletteWindow, active_colors, luminance

    owner = about.owner
    path = owner.engine.directory / "palette"

    def edit():
        about.edit_palette.emit("clicked")
        return next(w for w in Gtk.Window.list_toplevels() if isinstance(w, PaletteWindow) and w.get_visible())

    draft = edit()
    draft.entries[0].set_text("red; background: black")
    assert not draft.save.get_sensitive()
    draft.entries[0].set_text("ffffff")
    draft.entries[4].set_text("F6F8F3")
    assert not draft.save.get_sensitive() and draft.message.get_text() == owner.labels["paletteContrast"]
    draft.reset.emit("clicked")
    assert draft.save.get_sensitive()
    assert tuple(entry.get_text() for entry in draft.entries) == DEFAULT_COLORS
    draft.entries[0].set_text("6745a8")
    draft.close()
    assert owner.palette == "botanical" and not path.exists()

    draft = edit()
    assert draft.entries[0].get_text() == DEFAULT_COLORS[0]
    draft.entries[0].set_text("ffffff")
    draft.entries[3].set_text("#000000")
    with patch.object(GLib, "file_set_contents", side_effect=OSError):
        draft.save.emit("clicked")
        assert draft.get_visible() and owner.palette == "botanical" and not path.exists()
    draft.save.emit("clicked")
    assert owner.palette == "custom"
    saved = owner.custom_colors
    assert (saved[0], saved[3]) == ("#FFFFFF", "#000000")
    for dark in (True, False):
        accent, canvas, surface, _ = active_colors(saved, dark)
        for color in (canvas, surface):
            levels = (luminance(accent), luminance(color))
            assert (max(levels) + 0.05) / (min(levels) + 0.05) >= 4.5

    about.palette.set_selected(1)
    resumed = SitesWindow(owner.get_application(), owner.engine)
    assert resumed.palette == "ocean" and resumed.custom_colors == saved
    resumed.close_window()
    resumed.destroy()
    draft = edit()
    draft.reset.emit("clicked")
    draft.save.emit("clicked")
    assert owner.palette == "custom" and owner.custom_colors == DEFAULT_COLORS
    path.write_text("custom #FFFFFF #FFFFFF #FFFFFF #FFFFFF #FFFFFF #FFFFFF")
    resumed = SitesWindow(owner.get_application(), owner.engine)
    assert resumed.palette == "botanical" and resumed.custom_colors == DEFAULT_COLORS
    resumed.close_window()
    resumed.destroy()
    about.palette.set_selected(0)
    assert not path.exists()


def check_appearance(owner):
    settings = Gtk.Settings.get_default()
    key = "gtk-application-prefer-dark-theme"
    original = settings.get_property(key)
    owner.about.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, AboutWindow))
    assert dialog.link.get_uri() == "https://github.com/kinouzero/canabicultarr/releases"
    assert not dialog.update_status.get_visible()
    for response, message_key in (
        (OSError(), "serverAboutUnavailable"),
        ({"status": "serverAboutAvailable", "latest": "1.2.3"}, "serverAboutAvailable"),
    ):
        with patch.object(owner.engine, "check_update", side_effect=[response]) as lookup:
            dialog.check.emit("clicked")
            dialog.check.emit("clicked")
            deadline = time.monotonic() + 5
            while not dialog.check.get_sensitive():
                assert time.monotonic() < deadline
                GLib.MainContext.default().iteration(False)
            lookup.assert_called_once_with(dialog.version)
            assert dialog.update_status.get_text().startswith(owner.labels[message_key])
    assert "1.2.3" in dialog.update_status.get_text()
    for index, value in ((2, "dark"), (1, "light"), (0, "system")):
        dialog.theme.set_selected(index)
        assert not dialog.error.get_visible()
        assert restore_theme(owner.engine.directory) == value
        assert settings.get_property(key) == (original if not index else index == 2)
    directory = owner.engine.directory
    day = date(2026, 12, 27)
    for index, code, number, stamp, short in ((2, "fr", "1,5", "27/12/2026", "dim."),
                                               (1, "en", "1.5", "12/27/2026", "Sun")):
        dialog.language.set_selected(index)
        assert not dialog.error.get_visible()
        assert dialog.restart.get_visible() == (owner.language != code)
        dialog.palette.set_selected(index)
        dialog.close()
        resumed = SitesWindow(owner.get_application(), owner.engine)
        assert resumed.language == code
        assert resumed.palette == ("ocean" if index == 1 else "terracotta")
        assert display_number("1.5") == number and display_date(day) == stamp
        assert weekday(day, resumed.labels) == short
        resumed.close_window()
        resumed.destroy()
        dialog = AboutWindow(owner)
        assert dialog.language.get_selected() == dialog.palette.get_selected() == index
    dialog.language.set_selected(0)
    dialog.palette.set_selected(0)
    assert not (directory / "palette").exists() and not (directory / "language").exists()
    assert startup_language(directory) == owner.language and not dialog.restart.get_visible()
    check_custom_palette(dialog)
    (directory / "language").write_bytes(b"\xff")
    assert startup_language(directory) == owner.language
    (directory / "language").unlink()
    with patch.object(GLib, "file_set_contents", side_effect=OSError):
        dialog.language.set_selected(2)
        assert dialog.language.get_selected() == 0 and dialog.error.get_visible()
        assert not (directory / "language").exists()
    dialog.close()


def check_image_tools(owner):
    from PIL import Image, ImageDraw

    owner.image_tools.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, ImageToolsWindow))
    labels = owner.labels
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / "sample.png"
        image = Image.new("RGB", (240, 240), (36, 75, 47))
        draw = ImageDraw.Draw(image)
        for y in range(40, 240, 80):
            for x in range(40, 240, 80):
                draw.ellipse((x - 30, y - 30, x + 30, y + 30), fill=(205, 142, 63))
        image.save(path)
        dialog.analyze(path)
        wait(dialog)
        assert labels["photoAmber"] in dialog.results.get_text(), dialog.results.get_text()
        assert labels["photoLimited"] in dialog.results.get_text()
        assert dialog.preview.get_paintable() is not None
        assert dialog.markers.get_visible() and len(dialog.report["heads"]) == 9
        dialog.markers.set_active(False)
        assert not dialog.legend.get_visible()
        dialog.plant.set_text("Rose")
        dialog.note.set_text("First sample")
        dialog.save_result.emit("clicked")
        saved = dialog.selected
        assert saved[:2] == ("Rose", "First sample") and len(dialog.gallery) == 1
        path.unlink()
        from image_tools import read_illuminance
        device = Path(folder) / "iio:device0"
        device.mkdir()
        (device / "in_illuminance_ir_raw").write_text("250")
        (device / "in_illuminance_raw").write_text("123")
        assert read_illuminance(Path(folder)) is None
        (device / "in_illuminance_scale").write_text("0.5")
        (device / "in_illuminance_offset").write_text("-3")
        assert read_illuminance(Path(folder)) == 60
        (device / "in_illuminance_raw").unlink()
        direct = device / "in_illuminance_input"
        for value in ("nan", "inf", "-1", "broken"):
            direct.write_text(value)
            assert read_illuminance(Path(folder)) is None

        def settle():
            deadline = time.monotonic() + 5
            while dialog.reading:
                assert time.monotonic() < deadline
                GLib.MainContext.default().iteration(False)
                time.sleep(0.005)

        with patch("image_tools.read_illuminance", side_effect=lambda: read_illuminance(Path(folder))):
            dialog.tabs.set_visible_child_name("lightTool")
            settle()
            assert dialog.issue.get_text() == labels["ambientLightUnavailable"]
            assert not dialog.calibration.get_visible() and not dialog.pick.get_visible()
            assert not dialog.results.get_visible() and not dialog.preview.get_visible()
            dialog.analyze(path)
            assert not dialog.pending
            dialog.tabs.set_visible_child_name("trichomeTool")
            wait(dialog)
            direct.write_text("300.5")
            dialog.tabs.set_visible_child_name("lightTool")
            settle()
            assert "300.5" in dialog.results.get_text().replace(",", ".")
            dialog.ppfd.value.set_text("inf")
            dialog.ppfd.apply.emit("clicked")
            assert dialog.ppfd.result.get_text() == labels["invalidReference"]
            dialog.ppfd.value.set_text("100")
            dialog.ppfd.apply.emit("clicked")
            direct.write_text("150.25")
            dialog.poll_sensor()
            settle()
            assert "50" in dialog.ppfd.result.get_text()
            direct.write_text("0")
            dialog.poll_sensor()
            settle()
            assert dialog.results.get_visible() and not dialog.ppfd.apply.get_sensitive()
            assert "—" in dialog.ppfd.result.get_text()
            dialog.ppfd.clear.emit("clicked")
            direct.unlink()
            dialog.poll_sensor()
            settle()
            assert not dialog.timer and not dialog.calibration.get_visible()
            assert dialog.issue.get_text() == labels["ambientLightUnavailable"]
            dialog.tabs.set_visible_child_name("trichomeTool")
            wait(dialog)
        assert labels["photoAmber"] in dialog.results.get_text()
        Image.new("RGB", (2560, 640), (128, 128, 128)).save(path)
        dialog.analyze(path)
        wait(dialog)
        assert dialog.frame[1:] == (1280, 320)
        dialog.open_observation(None, saved)
        assert labels["photoAmber"] in dialog.results.get_text()
        dialog.remove_observation(None, saved)
        assert not dialog.gallery and not dialog.results.get_visible()
        path.write_bytes(b"invalid")
        dialog.analyze(path)
        wait(dialog)
        assert dialog.issue.get_text() == labels["photoError"]
        assert dialog.preview.get_paintable() is None and not dialog.results.get_visible()
    dialog.close()


def check_detach_confirmation(owner):
    fields = [dict(key=key, kind="toggle", label=key, required=False, value="false") for key in ("pump", "confirm")]
    panel = dict(title="detachEquipment", subject="", fields=fields, rows=[], searchable=True,
                 action="detachEquipment", canExport=False)
    with patch.object(owner.engine, "execute", return_value=dict(status=200, hasNext=False, panel=panel)) as request:
        page = WorkspaceWindow(owner, "detachRoom", "room", on_saved=lambda: None)
        page.present()
        wait(page)
        page.fields["pump"][1].set_active(True)
        assert not page.save.get_sensitive()
        page.save.emit("clicked")
        assert request.call_count == 1
        page.fields["confirm"][1].set_active(True)
        assert page.save.get_sensitive()
        page.fields["pump"][1].set_active(False)
        assert not page.save.get_sensitive()
        page.close()


def check_equipment_selection(owner):
    execute = owner.engine.execute

    def result(target, *args, **kwargs):
        if target.get("screen") != "disableEquipment":
            return execute(target, *args, **kwargs)
        if target.get("save"):
            return dict(status=422, error="equipmentChanged")
        prefix = target["search"]
        devices = [] if prefix == "none" else [f"{prefix}{n}:site" for n in range(20)]
        keys = devices + ["confirm"] if devices else []
        fields = [dict(key=key, kind="toggle", label="sensor", required=False, value="false") for key in keys]
        return dict(status=200, hasNext=False, panel=dict(
            title="disableEquipment", subject="Home", fields=fields, rows=[], searchable=True,
            action="disableEquipment" if fields else "", canExport=False,
        ))

    with patch.object(owner.engine, "execute", side_effect=result) as request:
        view = WorkspaceWindow(owner, "disableEquipment", "home")
        view.present()
        wait(view)

        def search(value):
            view.search.set_text(value)
            view.search_changed()
            wait(view)

        view.equipment_page.set_active(True)
        view.fields["confirm"][1].set_active(True)
        assert len(view.equipment) == 20 and view.save.get_sensitive()
        search("none")
        assert view.equipment_bar.get_visible() and not view.save.get_visible()
        assert "20 / 50" in view.equipment_count.get_text()
        search("A")
        assert not view.fields["confirm"][1].get_active()
        view.equipment_page.set_active(True)
        search("B")
        view.equipment_page.set_active(True)
        assert len(view.equipment) == 40 and not view.equipment_page.get_active()
        assert view.status.get_text() == owner.labels["equipmentSelectionLimit"]
        view.fields["B0:site"][1].set_active(True)
        view.fields["confirm"][1].set_active(True)
        view.fields["B1:site"][1].set_active(True)
        assert not view.save.get_sensitive() and not view.fields["confirm"][1].get_active()
        view.fields["confirm"][1].set_active(True)
        view.save.emit("clicked")
        wait(view)
        submitted, = [call.args[0]["values"] for call in request.call_args_list if call.args[0].get("save")]
        assert len(submitted) == 61 and submitted["B2:site"] == "false" and submitted["0:site"] == "true"
        assert view.status.get_text() == owner.labels["equipmentChanged"]
        search("")
        assert view.equipment_page.get_active()
        view.equipment_clear.emit("clicked")
        assert not view.equipment and not view.save.get_sensitive()
        view.close()


def check_connected_batch(dialog, screen="serverCareBatch"):
    def page_for(target):
        if target.get("save"):
            return dict(status=422, error="invalidWorkspace")
        fields = [
            dict(key="careType", kind="text", label="serverCareType", required=True, value=""),
            dict(key="comment", kind="notes", label="serverComment", required=False, value=""),
            dict(key="plant_current_1", kind="toggle", label="serverSelected", required=False, value="false"),
        ]
        panel = dict(title="serverCareBatch", subject="", fields=fields, action="save", rows=[],
                     searchable=True, canExport=False)
        return dict(status=200, hasNext=target["page"] == 1, panel=panel)

    with patch.object(dialog.account, "workspace", side_effect=page_for) as request:
        page = WorkspaceWindow(dialog.get_transient_for(), screen, "", connection=dialog)
        page.present()
        wait(page)
        assert not page.save.get_sensitive() and not page.empty.get_visible()
        page.fields["careType"][1].set_text("Inspection")
        page.fields["comment"][1].get_buffer().set_text("Review")
        page.fields["plant_current_1"][1].set_active(True)
        assert page.save.get_sensitive()
        page.next.emit("clicked")
        wait(page)
        assert page.current["page"] == 2 and not page.save.get_sensitive()
        assert page.fields["careType"][1].get_text() == "Inspection"
        assert not page.fields["plant_current_1"][1].get_active()
        page.fields["plant_current_1"][1].set_active(True)
        page.search.set_text("north")
        page.save.emit("clicked")
        assert not page.save.get_sensitive()
        page.search_changed()
        wait(page)
        assert page.current["page"] == 1 and page.current["search"] == "north"
        assert page.field_value(*page.fields["comment"]) == "Review"
        assert not page.fields["plant_current_1"][1].get_active()
        assert all(not call.args[0].get("save") for call in request.call_args_list)
        if screen == "guestMaintain":
            page.next.emit("clicked")
            wait(page)
            page.fields["plant_current_1"][1].set_active(True)
            page.save.emit("clicked")
            wait(page)
            sent = request.call_args.args[0]
            assert sent["save"] and sent["page"] == 2 and sent["search"] == "north"
            assert sent["values"]["plant_current_1"] == "true"
        page.close()


def check_connected_strain_batch(dialog):
    strain_id = "4c317ff0-c9c3-4481-9539-95d8c6b5b553"
    key = f"strain_{strain_id}_1"

    def page_for(target):
        if target.get("save"):
            return dict(status=200, hasNext=False)
        fields = [
            dict(key="is_f1", kind="choice", label="trait_f1", required=False, value="",
                 options=[dict(name="", value=value, label=label) for value, label in
                          (("", "keepValue"), ("true", "yes"), ("false", "no"))]),
            dict(key="seed_type", kind="choice", label="seedType", required=False, value="",
                 options=[dict(name="", value="", label="keepValue"), dict(name="", value="clear", label="clearValue")]),
            dict(key="thc", kind="text", label="thc", required=False, value=""),
            dict(key="aroma", kind="notes", label="aroma", required=False, value=""),
            dict(key=key, kind="toggle", label="serverSelected", subject="Alba", required=False, value="false"),
        ] if target["search"] != "missing" else []
        panel = dict(title="serverStrainBatch", subject="", fields=fields, action="save" if fields else "", rows=[],
                     searchable=True, canExport=False)
        return dict(status=200, hasNext=bool(fields) and target["page"] == 1, panel=panel)

    with patch.object(dialog.account, "workspace", side_effect=page_for) as request, patch.object(dialog, "run"):
        page = WorkspaceWindow(dialog.get_transient_for(), "serverStrainBatch", "", connection=dialog)
        page.present()
        wait(page)
        selected = page.fields[key][1]
        selected.set_active(True)
        assert not page.save.get_sensitive()
        page.fields["thc"][1].set_text("  ")
        assert not page.save.get_sensitive()
        page.save.emit("clicked")
        assert not page.pending
        page.fields["thc"][1].set_text(" 0 ")
        assert page.save.get_sensitive()
        page.fields["thc"][1].set_text("")
        assert not page.save.get_sensitive()
        aroma = page.fields["aroma"][1].get_buffer()
        aroma.set_text("Citrus")
        assert page.save.get_sensitive()
        aroma.set_text("   ")
        assert not page.save.get_sensitive()
        flag = page.fields["is_f1"][1]
        flag.set_selected(flag.values.index("false"))
        assert page.save.get_sensitive()
        flag.set_selected(flag.values.index(""))
        assert not page.save.get_sensitive()
        seed = page.fields["seed_type"][1]
        seed.set_selected(seed.values.index("clear"))
        assert page.save.get_sensitive()
        flag.set_selected(flag.values.index("false"))
        page.next.emit("clicked")
        wait(page)
        assert page.current["page"] == 2 and not page.save.get_sensitive()
        assert not page.fields[key][1].get_active()
        page.fields[key][1].set_active(True)
        page.search.set_text("missing")
        page.save.emit("clicked")
        assert not page.save.get_sensitive()
        page.search_changed()
        wait(page)
        assert page.empty.get_visible() and not page.save.get_visible()
        page.search.set_text("Alba")
        page.search_changed()
        wait(page)
        assert page.current["page"] == 1 and not page.fields[key][1].get_active()
        assert not page.save.get_sensitive()
        assert all(not call.args[0].get("save") for call in request.call_args_list)
        page.fields[key][1].set_active(True)
        assert page.save.get_sensitive()
        page.fields["thc"][1].set_text(" 0 ")
        page.save.emit("clicked")
        wait(page)
        saved, = [call.args[0]["values"] for call in request.call_args_list if call.args[0].get("save")]
        assert saved == {key: "true", "is_f1": "false", "seed_type": "clear", "aroma": "", "thc": "0"}
        assert not page.save.get_sensitive() and page.field_value(*page.fields["is_f1"]) == ""
        page.close()


def check_connected_navigation(dialog):
    assignments = {
        "serverDeviceLocations": ("serverChooseDeviceLocation", "serverDetachLocation"),
        "serverPlantDevices": ("serverChoosePlantDevice", "serverDetachPlantDevice"),
        "serverPlantChannels": ("serverChoosePlantChannel", "serverResetPlantChannels", "serverHidePlantChannels"),
    }
    pickers = {
        "serverChooseDeviceLocation": "serverAttachLocation",
        "serverChoosePlantDevice": "serverAttachPlantDevice",
        "serverChoosePlantChannel": "serverEditPlantChannel",
    }

    def link(screen, key=""):
        return dict(screen=screen, id=key, name=screen, label="", detail="", badge="", warning=False, at=None)

    def page_for(target):
        if target.get("save"):
            return dict(status=200, hasNext=False)
        screen = target["screen"]
        panel = dict(title=screen, subject="", fields=[], rows=[], action="", searchable=False, canExport=False)
        if screen == "guestPoints":
            panel["rows"] = [link("guestRestore", "plant")]
        elif screen == "guestRestore":
            panel["rows"] = [link("guestRemovePoint", "plant")]
        elif screen == "guestPlants":
            panel["rows"] = [link("guestPlant", "plant")]
        elif screen == "guestPlant":
            panel["rows"] = [link("guestTransition", "plant"), link("guestRemovePlant", "plant")]
        elif screen == "serverOfflineQueue":
            panel["rows"] = [link("serverOfflineChange", "pending")]
        elif screen == "serverOfflineChange":
            panel["rows"] = [link("serverOfflineDiscard", "pending"), link("serverOfflineMerge", "pending")]
        elif screen == "serverOfflineMerge":
            panel.update(title="offlineMerge", action="offlineMerge", fields=[
                dict(key="review_current", kind="toggle", label="serverConfirm", required=False, value="false")
            ])
        elif screen == "guestTransition":
            options = [dict(value=stage, name=stage) for stage in ("maturation", "archived")]
            panel.update(fields=[
                dict(key="stage", kind="choice", label="chooseStage", required=True, value="maturation", options=options),
                dict(key="harvestWeightGrams", kind="number", label="harvestWeightGrams", required=False, value=""),
            ], rows=[link("guestApplyPath", "archived"), link("guestApplyPath", "growth")], action="save")
        elif screen == "guestApplyPath":
            panel.update(rows=[dict(link(""), label="nextStageTarget", badge=target["id"])], action="save")
        elif screen == "serverFile":
            panel["rows"] = [link("serverFileDestinations", "root")]
        elif screen == "serverFileDestinations":
            panel["rows"] = ([link(screen, "child")] if target["id"] == "root"
                             else [link("serverAddFolder"), link("serverMoveFile")])
        elif screen == "serverRules":
            panel["rows"] = [link("serverChooseRuleChannel"), link("serverNewRule")]
        elif screen == "serverChooseRuleChannel":
            panel["rows"] = [link("serverNewRule")]
        elif screen == "serverNewRule":
            panel["rows"] = [link("serverAddThreshold"), link("serverAddMissing"),
                             dict(link(""), label="readingTrend", name="Channel", detail="0 → 42",
                                  readingTrend=[0.0, None, 1.0])]
        elif screen in ("serverAddFolder", "serverAddThreshold", "serverAddMissing"):
            panel.update(fields=[dict(key="name", kind="text", label="name", required=True, value="")], action="save")
        elif screen == "serverStrain":
            panel["rows"] = [link("serverSeedStocks"), link("serverUnlinkSeedStock"), link("serverStrainPhotos")]
        elif screen == "serverSeedStocks":
            panel["rows"] = [link("serverLinkSeedStock")]
        elif screen == "serverStrainPhotos":
            panel["rows"] = [link("serverStrainImages")]
        elif screen == "serverStrainImages":
            panel["rows"] = [link("serverLinkStrainImage")]
        elif screen in assignments:
            panel["rows"] = [link(choice, "choice") for choice in assignments[screen]]
        elif screen in pickers:
            panel["rows"] = [link(pickers[screen], "selection")]
        else:
            if screen == "serverOfflineDiscard":
                panel["title"] = "offlineDiscard"
            assert (screen in ("guestRemovePoint", "guestRemovePlant", "serverOfflineDiscard",
                               "serverMoveFile", "serverLinkSeedStock", "serverUnlinkSeedStock", "serverLinkStrainImage")
                    or screen in pickers.values() or any(screen in choices[1:] for choices in assignments.values()))
            panel.update(fields=[dict(key="confirm", kind="toggle", label="confirm", required=False, value="false")],
                         action="save")
        return dict(status=200, hasNext=False, panel=panel)

    with patch.object(dialog.account, "workspace", side_effect=page_for) as request, patch.object(dialog, "run"):
        for start, indices, destination in (
            ("guestPoints", (0, 0), "guestPoints"),
            ("guestPlants", (0, 0), "guestPlants"),
            ("guestPlants", (0, 1), "guestPlants"),
            ("serverOfflineQueue", (0, 0), "serverOfflineQueue"),
            ("serverOfflineQueue", (0, 1), "serverOfflineQueue"),
            ("guestPlants", (0, 0, 0), "guestPlants"),
            ("guestPlants", (0, 0, 1), "guestPlant"),
        ):
            page = WorkspaceWindow(dialog.get_transient_for(), start, "", connection=dialog)
            page.present()
            wait(page)
            for index in indices:
                page.rows.emit("row-activated", page.rows.get_row_at_index(index))
                wait(page)
            if "confirm" in page.fields:
                assert not page.save.get_sensitive()
                page.fields["confirm"][1].set_active(True)
            elif page.current["screen"] == "serverOfflineMerge":
                assert not page.save.get_sensitive()
                page.fields["review_current"][1].set_active(True)
                assert page.save.get_sensitive()
            elif page.current["screen"] == "guestTransition":
                field, weight = page.fields["harvestWeightGrams"]
                assert field["required"] and weight.get_parent().get_visible()
                weight.set_text("25")
                page.fields["stage"][1].set_selected(1)
                assert not weight.get_parent().get_visible() and not weight.get_text()
            page.save.emit("clicked")
            wait(page)
            assert page.current["screen"] == destination
            page.close()

        for start, choices in assignments.items():
            page = WorkspaceWindow(dialog.get_transient_for(), start, "record", connection=dialog)
            page.present()
            wait(page)
            for index, choice in enumerate(choices):
                page.rows.emit("row-activated", page.rows.get_row_at_index(index))
                wait(page)
                if choice in pickers:
                    page.rows.emit("row-activated", page.rows.get_row_at_index(0))
                    wait(page)
                assert page.current["screen"] == pickers.get(choice, choice)
                page.fields["confirm"][1].set_active(True)
                page.save.emit("clicked")
                wait(page)
                assert request.call_args_list[-2].args[0]["save"]
                assert request.call_args.args[0] == page.current and not page.history
                assert page.current["screen"] == start and page.current["id"] == "record"
            page.close()

        page = WorkspaceWindow(dialog.get_transient_for(), "serverFile", "", connection=dialog)
        page.present()
        wait(page)
        for _ in range(3):
            page.rows.emit("row-activated", page.rows.get_row_at_index(0))
            wait(page)
        page.fields["name"][1].set_text("Test")
        page.save.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverFileDestinations" and page.current["id"] == "child"
        page.rows.emit("row-activated", page.rows.get_row_at_index(1))
        wait(page)
        assert not page.save.get_sensitive()
        page.save.emit("clicked")
        assert not page.pending and page.current["screen"] == "serverMoveFile"
        switch = page.fields["confirm"][1]
        switch.set_active(True)
        assert page.save.get_sensitive()
        switch.set_active(False)
        assert not page.save.get_sensitive()
        switch.set_active(True)
        page.save.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverFile" and not page.history
        page.close()

        for start, indices, action, destination in (
            ("serverRules", (0, 0, 0), "serverAddThreshold", "serverRules"),
            ("serverRules", (1, 1), "serverAddMissing", "serverRules"),
            ("serverChooseRuleChannel", (0, 1), "serverAddMissing", "serverNewRule"),
        ):
            page = WorkspaceWindow(dialog.get_transient_for(), start, "channel", connection=dialog)
            page.present()
            wait(page)
            for index in indices:
                page.rows.emit("row-activated", page.rows.get_row_at_index(index))
                wait(page)
            assert page.current["screen"] == action
            page.fields["name"][1].set_text("Test")
            page.save.emit("clicked")
            wait(page)
            assert page.current["screen"] == destination
            if destination == "serverRules":
                assert page.current["id"] == "channel" and not page.history
            page.close()

        page = WorkspaceWindow(dialog.get_transient_for(), "serverStrain", "", connection=dialog)
        page.present()
        wait(page)
        for indices, action, destination in (
            ((0, 0), "serverLinkSeedStock", "serverStrain"),
            ((1,), "serverUnlinkSeedStock", "serverStrain"),
            ((2, 0, 0), "serverLinkStrainImage", "serverStrainPhotos"),
        ):
            for index in indices:
                page.rows.emit("row-activated", page.rows.get_row_at_index(index))
                wait(page)
            assert page.current["screen"] == action
            page.fields["confirm"][1].set_active(True)
            page.save.emit("clicked")
            wait(page)
            assert page.current["screen"] == destination
        page.back.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverStrain" and not page.history
        page.close()


def check_connected_photo_upload(dialog):
    from PIL import Image

    def link(screen, thumbnail=None):
        return dict(screen=screen, id="choice", name=screen, label="", detail="", badge="", warning=False,
                    at=None, thumbnail=thumbnail)

    reject_upload = True

    def serve(operation, *, session, workspace, photo=None):
        nonlocal reject_upload
        assert operation == "workspace" and session == "disposable"
        screen = workspace["screen"]
        if workspace.get("save"):
            if screen == "serverLinkRecordImage":
                assert photo is None and workspace["values"] == {"confirm": "true"}
            else:
                assert screen == "serverUploadImage" and workspace["values"] == {"photo": ""}
                assert photo == replacement.read_bytes()
                if reject_upload:
                    reject_upload = False
                    return {"record": dict(status=422, error="invalidWorkspace")}
            return {"record": dict(status=200, hasNext=False)}
        assert photo is None
        panel = dict(title=screen, subject="", action="", rows=[], fields=[], searchable=False, canExport=False)
        if screen == "serverUploadImage":
            panel.update(action="serverUploadPhoto", fields=[
                dict(kind="photo", key="photo", label="serverChoosePhoto", value="", required=True)
            ])
        elif screen == "serverLinkRecordImage":
            panel.update(action="save", fields=[
                dict(kind="toggle", key="confirm", label="confirm", value="false", required=False)
            ])
        else:
            target = {
                "serverPlantPhotos": "serverRecordImages", "serverLocationPhotos": "serverRecordImages",
                "serverRecordImages": "serverLinkRecordImage",
            }.get(screen, "serverStrainImages")
            panel["rows"] = [link("serverUploadImage"), link(target, thumbnail)]
        return {"record": dict(status=200, hasNext=False, panel=panel)}

    def open_row(index):
        page.rows.emit("row-activated", page.rows.get_row_at_index(index))
        wait(page)

    with tempfile.TemporaryDirectory() as tmp, patch.object(dialog.account.engine, "connection", side_effect=serve) as call, \
            patch.object(dialog.account.engine, "execute") as local, patch.object(dialog, "run"):
        sample = Path(tmp) / "sample.jpg"
        replacement = Path(tmp) / "replacement.png"
        Image.new("RGB", (80, 48)).save(sample)
        Image.new("RGB", (40, 72)).save(replacement)
        thumbnail = base64.b64encode(sample.read_bytes()).decode()
        page = WorkspaceWindow(dialog.get_transient_for(), "serverStrainPhotos", "strain", connection=dialog)
        page.present()
        wait(page)
        image = page.rows.get_row_at_index(1).get_child().get_first_child()
        assert isinstance(image, Gtk.Image) and image.get_paintable()
        open_row(1)
        open_row(0)
        assert not page.save.get_sensitive()
        photo = page.fields["photo"][1]
        import_media(page, photo.choose, sample)
        assert page.save.get_sensitive() and photo.preview.get_paintable()
        with patch.object(Gtk.FileChooserNative, "new") as picker:
            photo.choose.emit("clicked")
            chooser = picker.return_value
            chooser.connect.call_args.args[1](chooser, Gtk.ResponseType.CANCEL)
        assert photo.data == sample.read_bytes()
        page.back.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverStrainImages"
        assert not any(c.kwargs.get("photo") for c in call.call_args_list)
        open_row(0)
        photo = page.fields["photo"][1]
        assert not page.save.get_sensitive() and not photo.preview.get_paintable()
        invalid = Path(tmp) / "invalid.png"
        for data in (b"%PDF-1.4", sample.read_bytes() + bytes(2097152)):
            invalid.write_bytes(data)
            import_media(page, photo.choose, invalid)
            assert not page.save.get_sensitive() and page.status.get_text() == page.labels["serverPhotoHint"]
        import_media(page, photo.choose, sample)
        photo.remove_button.emit("clicked")
        assert not page.save.get_sensitive() and not photo.preview.get_paintable()
        import_media(page, photo.choose, sample)
        import_media(page, photo.choose, replacement)
        page.save.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverUploadImage" and page.status.get_visible()
        assert page.save.get_sensitive() and photo.data == replacement.read_bytes()
        page.save.emit("clicked")
        wait(page)
        assert page.current["screen"] == "serverStrainPhotos" and not page.history
        assert call.call_args.kwargs["workspace"]["screen"] == "serverStrainPhotos"
        page.close()

        for gallery, via_picker in (("serverPlantPhotos", True), ("serverLocationPhotos", False)):
            page = WorkspaceWindow(dialog.get_transient_for(), gallery, "record", connection=dialog)
            page.present()
            wait(page)
            open_row(1)
            open_row(1)
            assert page.current["screen"] == "serverLinkRecordImage"
            page.fields["confirm"][1].set_active(True)
            page.save.emit("clicked")
            wait(page)
            assert page.current["screen"] == gallery and not page.history
            if via_picker:
                open_row(1)
            open_row(0)
            import_media(page, page.fields["photo"][1].choose, replacement)
            page.save.emit("clicked")
            wait(page)
            assert page.current["screen"] == gallery and not page.history
            page.close()
        assert sum(c.kwargs.get("photo") is not None for c in call.call_args_list) == 4
        local.assert_not_called()


def check_connected_reports(dialog):
    owner = dialog.get_transient_for()
    sensor = "7e8054bd-2607-4a81-acb9-d38bdb35736b"
    stamp = "2026-03-19T13:42:21.123456Z"
    query = dict(screen="serverTrendWeek", id=sensor, page=1, search="")
    panel = dict(title="serverTrendWeek", subject="Channel", fields=[], rows=[], action="",
                 searchable=False, canExport=True, reportAsOf=stamp)
    with (
        patch.object(dialog.account.engine, "connection") as request,
        patch("workspace.save_copy") as save,
        patch.object(dialog.account.engine, "execute") as local,
    ):
        request.return_value = {"record": dict(status=200, panel=panel, hasNext=False)}
        page = WorkspaceWindow(owner, query["screen"], sensor, connection=dialog)
        page.present()
        wait(page)
        assert page.export_menu.get_visible() and not page.export.get_visible()
        choices = page.export_menu.get_popover().get_child()
        request.return_value = {"record": dict(status=409, error="fileUnavailable")}
        choices.get_last_child().emit("clicked")
        wait(page)
        save.assert_not_called()
        assert page.status.get_visible() and page.export_menu.get_sensitive() and not page.closed
        for button, extension in ((choices.get_last_child(), "pdf"), (choices.get_first_child(), "csv")):
            file = dict(name=f"trend.{extension}", content="AQID")
            request.return_value = {"record": dict(status=200, data=[dict(file=file)])}
            button.emit("clicked")
            wait(page)
            request.assert_called_with("workspace", session="disposable",
                                       workspace=dict(query, exportFormat=extension, reportAsOf=stamp,
                                                      reportLocale=owner.language))
            save.assert_called_with(page, page.status, file)
            assert not page.saved and "exportFormat" not in page.current and not page.closed

        for blocked in (dict(panel, reportAsOf=""), dict(panel, canExport=False)):
            request.return_value = {"record": dict(status=200, panel=blocked, hasNext=False)}
            page.load(page.current)
            wait(page)
            assert not page.export_menu.get_visible() and not page.export.get_visible()
            page.load(page.current, export=True, file_type="pdf")
            assert not page.pending
        local.assert_not_called()
        page.close()


def check_connected_workspace(dialog, button, call):
    def enabled():
        return any(isinstance(widget, Gtk.Button) and widget.get_label() == dialog.labels["connectedWorkspace"]
                   for widget in dialog.panel)

    def open_workspace():
        button("connectedWorkspace").emit("clicked")
        return next(win for win in Gtk.Window.list_toplevels()
                    if isinstance(win, WorkspaceWindow) and win.get_transient_for() == dialog)

    assert not enabled()
    dialog.state["workspaceEnabled"] = True
    dialog.directory()
    assert enabled()
    check_detach_confirmation(dialog.get_transient_for())
    check_equipment_selection(dialog.get_transient_for())
    check_connected_batch(dialog)
    check_connected_batch(dialog, "guestMaintain")
    check_connected_strain_batch(dialog)
    check_connected_navigation(dialog)
    check_connected_photo_upload(dialog)
    check_connected_reports(dialog)
    origin = dialog.state["origin"]
    for invalid in (None, "", "/", "//host", "/x/../y", "/x?test", "/x#test", "/x%2f", "/X", "/x/", "/x\n", "/é"):
        assert workspace_url(origin, invalid) is None
    for invalid in ("http://host", "https://user:pass@host", origin + "/x", "https://host:65536"):
        assert workspace_url(invalid, "/account/security") is None
    link = dict(screen="serverEdit", id="north", name="North", label="", detail="", badge="", warning=False, at=None)
    field = dict(key="name", label="name", value="North", kind="text", required=True)
    home = dict(title="connectedWorkspace", subject="", fields=[field], action="", rows=[link, dict(link, screen="sitePhotos")],
                searchable=False, canExport=True, webPath="/account/security")
    form = dict(home, rows=[], action="save", webPath="//invalid")
    saved = dict(status=200, hasNext=False)
    read = dict(status=200, hasNext=False, panel=home)
    guest = dict(home, title="guestHome", fields=[], rows=[dict(link, screen="guestNewPlant", id=""), link])
    guest_form = dict(form, title="guestNewPlant", fields=[dict(field, value="")])
    call.side_effect = [
        {"record": dict(read, panel=guest)}, {"record": dict(read, panel=guest_form)}, {"record": saved},
        {"record": dict(read, panel=guest)}, {"state": dialog.state},
        {"record": read}, {"record": dict(read, panel=form)}, {"record": saved}, {"record": read},
        {"state": dialog.state}, {"record": read}, {"record": {"status": 403, "error": "accessDenied"}},
    ]
    with patch.object(dialog.account.engine, "execute") as local:
        page = open_workspace()
        wait(page)
        call.assert_called_with("workspace", session="disposable",
                                workspace=dict(screen="serverHome", id="", page=1, search=""))
        assert not page.web.get_visible() and not page.rows.get_row_at_index(1).get_activatable()
        # A structured card cannot turn a server route into an action during a guest session.
        card = dict(stageName="Early", traits=["trait_f1"], wateringDue=True, day=8)
        plant = dict(link, screen="serverPlant", name="Rose · #12345678", id="12345678-plant",
                     thumbnail="invalid base64", card=card)
        assert not page.row(plant, "guest", gallery=True).get_activatable()
        row = page.row(plant, "server", gallery=True)
        assert row.get_activatable()

        texts = list(labels_in(row))
        assert "Rose" in texts and "#12345678" in texts and page.labels["connectedWatering"] in texts
        assert page.labels["connectedStageDay"].format(day=8) in texts
        card.update(since=0, due=14 * 86400000 - 3600000)
        timed = page.row(plant, "server")
        assert page.labels["connectedStageAge"].format(week=2, day=8) + " / 14" in labels_in(timed)
        with patch.dict(page.current, screen="serverItems"):
            stock = dict(link, screen="serverItem", label="serverTypeSeeds", detail="Lot · 2 · 12",
                         badge="serverLowStock", warning=True)
            assert not page.row(stock, "guest").get_activatable()
            visible = list(labels_in(page.row(stock, "server")))
            assert "Lot · 2" in visible and "12" in visible and page.labels["serverLowStock"] in visible
        with patch.dict(page.current, screen="serverStockBalances"):
            balance = page.row(dict(link, screen="", detail="0.250 m"), "server")
            assert not balance.get_activatable() and "0.250 m" in labels_in(balance)
        page.rows.emit("row-activated", page.rows.get_row_at_index(0))
        wait(page)
        page.fields["name"][1].set_text("Rose")
        page.save.emit("clicked")
        wait(page)
        assert call.call_args_list[-2].kwargs["workspace"] == dict(
            screen="guestNewPlant", id="", page=1, search="", save=True, values={"name": "Rose"})
        call.assert_called_with("workspace", session="disposable",
                                workspace=dict(screen="serverHome", id="", page=1, search=""))
        page.close()
        wait(dialog)
        call.assert_called_with("refresh", session="disposable")
        page = open_workspace()
        wait(page)
        assert not page.export.get_visible() and not page.rows.get_row_at_index(1).get_activatable()
        assert page.web.get_visible()
        with patch.object(Gio.AppInfo, "launch_default_for_uri_async") as launch:
            page.web.emit("clicked")
            assert launch.call_args.args[0] == origin + "/account/security"
            with patch.object(Gio.AppInfo, "launch_default_for_uri_finish", return_value=False):
                launch.call_args.args[3](None, None)
                assert page.status.get_visible() and page.status.get_text() == page.labels["noBrowser"]
        page.fields["name"][1].set_text("Draft")
        page.rows.emit("row-activated", page.rows.get_row_at_index(0))
        wait(page)
        assert not page.web.get_visible()
        page.fields["name"][1].set_text("East")
        page.save.emit("clicked")
        wait(page)
        assert call.call_args_list[-2].kwargs["workspace"] == dict(
            screen="serverEdit", id="north", page=1, search="", save=True, values={"name": "East"})
        assert page.current["screen"] == "serverHome" and page.fields["name"][1].get_text() == "Draft"
        page.close()
        wait(dialog)
        call.assert_called_with("refresh", session="disposable")
        page = open_workspace()
        wait(page)
        page.rows.emit("row-activated", page.rows.get_row_at_index(0))
        wait(page)
        assert page.closed and dialog.state["error"] == "accessDenied" and not enabled()
        assert not dialog.state["sites"] and not dialog.state["stock"]
        local.assert_not_called()
    call.side_effect = None


def check_workspace(owner, screen):
    assert owner.workspace.get_visible()
    owner.workspace.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow))
    wait(dialog)
    assert dialog.current["screen"] == screen and not dialog.status.get_visible()
    assert not dialog.web.get_visible()

    def open_row(target):
        index = 0
        while row := dialog.rows.get_row_at_index(index):
            if row.record["screen"] == target:
                dialog.rows.emit("row-activated", row)
                wait(dialog)
                assert dialog.current["screen"] == target and not dialog.status.get_visible()
                return
            index += 1
        raise AssertionError(f"Missing workspace destination {target}")

    if screen == "home":
        open_row("careTypes")
        for name in ("Inspection", "Review"):
            open_row("newCareType")
            dialog.fields["name"][1].set_text(name)
            dialog.save.emit("clicked")
            wait(dialog)
        open_row("careType")
        open_row("mergeCareType")
        open_row("retireCareType")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == "careTypes"
        assert [row.record["name"] for row in dialog.rows if row.record["screen"] == "careType"] == ["Review"]
        open_row("careType")
        open_row("retireCareType")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == "careTypes"
        assert not any(row.record["screen"] == "careType" for row in dialog.rows)
        dialog.back.emit("clicked")
        wait(dialog)
        open_row("templates")
        open_row("newTemplate")
        name, body = dialog.fields["name"][1], dialog.fields["body"][1]
        name.set_text("Observation")
        dialog.save.emit("clicked")
        assert dialog.status.get_visible() and name.get_text() == "Observation"
        body.get_buffer().set_text("Contrôle de {plant}")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == "templates"
        dialog.search.set_text("obser")
        dialog.search.emit("activate")
        wait(dialog)
        open_row("template")
        assert dialog.fields["name"][1].get_text() == "Observation"
        buffer = dialog.fields["body"][1].get_buffer()
        assert buffer.get_text(*buffer.get_bounds(), False) == "Contrôle de {plant}"
        dialog.back.emit("clicked")
        wait(dialog)
        assert dialog.search.get_text() == "obser"
    elif screen == "stockPlaces":
        assert not dialog.empty.get_visible()
        open_row("newPlace")
        dialog.fields["name"][1].set_text("Shelf")
        dialog.save.emit("clicked")
        wait(dialog)
        open_row("stockMove")
        target = dialog.fields["target"][1]
        assert len(target.values) == 2
        target.set_selected(1)
        dialog.fields["quantity"][1].set_text("0,5")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == screen
        open_row("stockTransfers")
        assert dialog.rows.get_row_at_index(0).record["detail"] == "0.500 m"
        dialog.go_back()
        wait(dialog)
        open_row("stockAt")
        dialog.fields["quantity"][1].set_text("0.25")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == screen
    elif screen == "site":
        open_row("schedules")
        dialog.back.emit("clicked")
        wait(dialog)
        open_row("overview")
        assert dialog.subject.get_text() == owner.parents[-1][0]
        initial = [row.record["label"] for row in dialog.rows]
        open_row("overviewLayout")
        editor = dialog.fields["sections"][1]
        editor.lines["locationReport"][1].set_active(False)
        editor.lines["harvestReport"][2].emit("clicked")
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == "overview"
        updated = [row.record["label"] for row in dialog.rows]
        assert "locationReport" not in updated
        assert updated[:2] == ["harvestReport", "stageDeadlines"]
        assert dialog.export_menu.get_visible() and not dialog.export.get_visible()
        choices = dialog.export_menu.get_popover().get_child()
        assert len(list(choices)) == 4
        with patch("workspace.save_copy") as save:
            choices.get_last_child().emit("clicked")
            wait(dialog)
            pdf = save.call_args.args[2]
            assert pdf["name"].endswith(".pdf") and base64.b64decode(pdf["content"]).startswith(b"%PDF-")
            for button, days in ((choices.get_first_child(), 7), (choices.get_last_child().get_prev_sibling(), 30)):
                button.emit("clicked")
                wait(dialog)
                csv = save.call_args.args[2]
                contents = base64.b64decode(csv["content"])
                assert csv["name"].endswith(".csv") and contents.count(b'"activityReport","waterings"') == days
                assert b'"locationReport"' not in contents
            assert "firstDay" not in dialog.current and "format" not in dialog.current
        open_row("overviewLayout")
        editor = dialog.fields["sections"][1]
        for _, switch, _, _ in editor.lines.values():
            switch.set_active(False)
        dialog.save.emit("clicked")
        wait(dialog)
        assert [row.record["label"] for row in dialog.rows] == ["overviewEmpty", "overviewLayout"]
        assert not dialog.export.get_visible() and not dialog.export_menu.get_visible()
        open_row("overviewLayout")
        dialog.fields["sections"][1].lines["locations"][1].set_active(True)
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.export_menu.get_visible() and not dialog.export.get_visible()
        choices = dialog.export_menu.get_popover().get_child()
        assert len(list(choices)) == 2
        with patch("workspace.save_copy") as save:
            choices.get_last_child().emit("clicked")
            wait(dialog)
            assert base64.b64decode(save.call_args.args[2]["content"]).startswith(b"%PDF-")
            choices.get_first_child().emit("clicked")
            wait(dialog)
            csv = save.call_args.args[2]
            assert csv["name"].endswith(".csv") and b'"locations"' in base64.b64decode(csv["content"])
        open_row("overviewLayout")
        dialog.fields["sections"][1].reset.emit("clicked")
        dialog.save.emit("clicked")
        wait(dialog)
        assert [row.record["label"] for row in dialog.rows] == initial
        open_row("sitePeriods")
        open_row("dailyActivity")
        assert dialog.export.get_visible() and not dialog.pager.get_visible()
        days = [row for row in dialog.rows if row.record["screen"] == "activityDay"]
        assert len(days) == 7
        today = days[0].record["dailyActivity"]
        assert today["day"] == date.today().isoformat()
        assert days[-1].record["dailyActivity"]["day"] == dialog.current["firstDay"]
        with patch("workspace.save_copy") as save:
            dialog.export.emit("clicked")
            wait(dialog)
            lines = base64.b64decode(save.call_args.args[2]["content"]).decode("utf-8-sig").splitlines()
            assert len(lines) == 8 and today["day"] in lines[-1]
        open_row("activityDay")
        assert today["day"] in dialog.subject.get_text()
        assert dialog.export.get_visible()
        for screen_name in ("dailyActivity", "sitePeriods"):
            dialog.go_back()
            wait(dialog)
            assert dialog.current["screen"] == screen_name
        open_row("siteActivity")
        assert dialog.export.get_visible()
        with patch.object(owner.engine, "execute", return_value={"status": 422, "error": "reportTooLarge"}):
            dialog.export.emit("clicked")
            wait(dialog)
            assert dialog.status.get_text() == owner.labels["reportTooLarge"]
            assert dialog.scroll.get_sensitive() and dialog.export.get_sensitive()
        with patch("workspace.save_copy") as save:
            dialog.export.emit("clicked")
            wait(dialog)
            csv = save.call_args.args[2]
            assert csv["name"].endswith(".csv")
            contents = base64.b64decode(csv["content"]).decode("utf-8-sig")
            assert "Flora" in contents and "Étage" in contents
        open_row("plant")
        assert not dialog.export.get_visible()
        assert "Flora" in dialog.subject.get_text()
        for _ in range(3):
            dialog.back.emit("clicked")
            wait(dialog)
        open_row("locations")
        assert dialog.search.get_visible()
        for _ in range(2):
            dialog.back.emit("clicked")
            wait(dialog)
        open_row("stageMoves")
        open_row("moveTargets")
        open_row("moveTarget")
        assert not dialog.fields and dialog.save.get_visible()
        dialog.save.emit("clicked")
        wait(dialog)
        assert dialog.current["screen"] == "moveTargets"
        assert dialog.rows.get_row_at_index(0).record["label"] == "keepLocation"
    else:
        open_row("useTemplate")
        choice = dialog.fields["template"][1]
        assert choice.get_selected() == 0 and len(choice.values) == 2
        choice.set_selected(1)
        dialog.fields["note"][1].get_buffer().set_text("Draft")
        open_row("templatePreviews")
        assert dialog.rows.get_row_at_index(1).record["detail"] == "Contrôle de Flora"
        dialog.back.emit("clicked")
        wait(dialog)
        assert dialog.fields["template"][1].get_selected() == 1
        note = dialog.fields["note"][1].get_buffer()
        assert note.get_text(*note.get_bounds(), False) == "Draft"
    dialog.close()
    wait(owner)


def check_connected_plant_browser(labels):
    changes = []
    plants = [
        dict(id=f"ref-{i}", label=f"Plant {i:02}", category="active" if i < 20 else "planned",
             isStageDue=i == 12, stageDueAt=1000 if i == 12 else None,
             facts=[dict(label="strain", value="Iris" if i == 21 else "Rose"),
                    dict(label="plantLocation", value="Attic" if i == 20 else "Hall")])
        for i in range(22)
    ]
    plants[12].update(accessLabels=["plantReadOnly"], pendingCount=2, pausedCount=1, scheduleGroup="filterStageDue")
    plants[13].update(stageDueAt=3000, scheduleGroup="connectedWeek", wateringDue=True)
    plants[12]["facts"].append(dict(label="nextStageAction", terms=["plantEvent_harvest"]))
    plants[13]["facts"].extend([dict(label="nextStageAction", value="Move upstairs"),
                                dict(label="plannedWatering", terms=["plantWithoutFertilizer"])])
    plants[14].update(stageDueAt=2000, scheduleGroup="connectedWeek")
    plants[15].update(stageDueAt=800000000, scheduleGroup="connectedLater")
    plants[15]["facts"].append(dict(label="nextStageAction", value="X" * 80))
    picker = ConnectedPlantPicker(labels, plants, None, lambda: changes.append(picker.current["id"]))
    assert picker.current is None and len(list(picker.results)) == 20
    picker.next.emit("clicked")
    assert len(list(picker.results)) == 2
    picker.search.set_text("iRIS")
    assert picker.page == 1 and picker.rows == [plants[21]]
    picker.category.set_selected(1)
    assert not picker.rows and picker.summary.get_text() == labels["noMatches"]
    picker.reset.emit("clicked")
    picker.search.set_text("attic")
    assert picker.rows == [plants[20]]
    picker.search.set_text(" #REF-12 ")
    assert picker.rows == [plants[12]]
    picker.reset.emit("clicked")
    picker.sort.set_selected(1)
    assert picker.rows[0] is plants[12]
    picker.category.set_selected(4)
    assert picker.rows == [plants[12]] and not changes
    lines = [cell.get_text() for cell in picker.results.get_row_at_index(0).get_child()]
    assert any(labels["plantReadOnly"] in line for line in lines)
    assert any(labels["plantEvent_harvest"] in line and labels["filterStageDue"] in line for line in lines)
    assert any(labels["pending"] in line and labels["pendingPaused"] in line for line in lines)
    picker.results.emit("row-activated", picker.results.get_row_at_index(0))
    assert changes == ["ref-12"]
    picker.change.emit("clicked")
    picker.reset.emit("clicked")
    picker.next.emit("clicked")
    week = picker.shortcuts["connectedWeek"]
    week.emit("clicked")
    assert picker.page == 1 and picker.rows == [plants[14], plants[13]] and week.get_active()
    picker.search.set_text("#ref-14")
    assert picker.rows == [plants[14]] and week.get_label().endswith("(1)")
    assert picker.shortcuts["connectedWatering"].get_label().endswith("(0)")
    picker.search.set_text("")
    picker.shortcuts["connectedLater"].emit("clicked")
    assert picker.rows == [plants[15]] and not week.get_active()
    # A single long name must not push the filter and reset controls outside a narrow window.
    assert picker.measure(Gtk.Orientation.HORIZONTAL, -1).minimum <= 460
    watering = picker.shortcuts["connectedWatering"]
    watering.emit("clicked")
    assert picker.rows == [plants[13]] and watering.get_active()
    lines = [cell.get_text() for cell in picker.results.get_row_at_index(0).get_child()]
    assert any("Move upstairs" in line for line in lines)
    assert any(labels["connectedWatering"] in line and labels["plantWithoutFertilizer"] in line for line in lines)
    watering.emit("clicked")
    assert len(picker.rows) == 22 and not watering.get_active()
    picker.change.emit("clicked")
    assert picker.current is plants[12] and changes == ["ref-12"]
    restricted = ConnectedPlantPicker(labels, plants[:10], "ref-12", lambda: None)
    assert restricted.current is None and restricted.browser.get_visible() and not restricted.shortcuts
    assert restricted.calendar is None

    # A date filter narrows the browser, never the existing selection or the day counts.
    sunday = date(2026, 3, 29)
    midnight = reminder_time(sunday, 0, 0)
    monday = reminder_time(date(2026, 3, 30), 0, 0)
    dated = [dict(id=str(i), label=f"Plant {i:02}", category="active", scheduleGroup="connectedWeek",
                  stageDueAt=deadline) for i, deadline in enumerate([midnight - 1] + [midnight] * 20 +
                                                                    [monday - 1, monday])]
    undated = dict(id="water", label="Water only", category="active", wateringDue=True)
    browser = ConnectedPlantPicker(labels, dated + [undated], "water", lambda: changes.append("unexpected"))
    browser.change.emit("clicked")
    calendar = browser.calendar
    grid = calendar.grid
    grid.anchor = sunday
    calendar.toggle.emit("clicked")
    assert len(browser.rows) == 22 and grid.get_visible()
    grid.buttons[sunday].emit("clicked")
    assert len(browser.rows) == 21 and calendar.day == sunday
    browser.next.emit("clicked")
    assert len(list(browser.results)) == 1
    grid.buttons[sunday].emit("clicked")
    assert browser.page == 1 and len(browser.rows) == 22 and calendar.day is None
    grid.mode.set_selected(1)
    assert len(browser.rows) == 23
    adjacent = date(2026, 4, 1)
    grid.buttons[adjacent].emit("clicked")
    assert grid.anchor == sunday and not browser.rows
    grid.buttons[adjacent].emit("clicked")
    assert len(browser.rows) == 23
    grid.buttons[sunday].emit("clicked")
    browser.search.set_text("#22")
    assert not browser.rows and grid.buttons[date(2026, 3, 30)].get_tooltip_text().endswith(" · 1")
    browser.search.set_text("")
    browser.shortcuts["connectedWatering"].emit("clicked")
    assert browser.rows == [undated] and not calendar.get_visible() and not calendar.toggle.get_active()
    browser.reset.emit("clicked")
    assert len(browser.rows) == 24 and not grid.get_visible() and calendar.get_visible()
    assert browser.current is undated and changes == ["ref-12"]


def check_connected_directory_browser(labels):
    entries = [
        dict(id=f"ref-{i}", name=f"Alpine {i:02}", facts=[
            dict(label="catalogReference", value=f"Code-{i}"),
            dict(label="catalogPlants", value=str(10 if i == 21 else 2 if i == 20 else 0)),
            dict(label="plantTraits", terms=["trait_triploid", "trait_f1"] if i == 21 else ["trait_indica"]),
            dict(label="catalogParents", value="Rose × Lily" if i >= 20 else "Rose"),
        ]) for i in range(22)
    ]
    changes = []
    picker = ConnectedDirectoryPicker(labels, "strain", entries, None, lambda: changes.append(picker.current))
    assert not picker.browser.get_visible() and not changes
    picker.change.emit("clicked")
    picker.next.emit("clicked")
    assert len(list(picker.results)) == 2
    picker.search.set_text("lILy")
    picker.sort.set_selected(1)
    assert picker.page == 1 and picker.rows == [entries[21], entries[20]]
    for key in ("trait_f1", "trait_triploid"):
        picker.category.set_selected(picker.filters.index(key))
        assert picker.rows == [entries[21]]
    picker.category.set_selected(picker.filters.index("catalogNoPlants"))
    assert not picker.rows and picker.summary.get_text() == labels["catalogNoMatches"]
    picker.reset.emit("clicked")
    picker.search.set_text(" #ref-21 ")
    picker.results.emit("row-activated", picker.results.get_row_at_index(0))
    assert changes == [entries[21]] and not picker.browser.get_visible()
    picker.change.emit("clicked")
    picker.search.set_text("code-20")
    picker.change.emit("clicked")
    assert changes == [entries[21]] and picker.current is entries[21]
    picker.clear.emit("clicked")
    assert changes == [entries[21], None]

    entries = [
        dict(id="room", name="West › Bench", facts=[dict(label="catalogKind", terms=["catalogRoom"]),
             dict(label="catalogReference", value="B5"), dict(label="catalogDirectPlants", value="0")]),
        dict(id="zone", name="West › Bench › Window", facts=[dict(label="catalogKind", terms=["catalogZone"]),
             dict(label="catalogReference", value="B6"), dict(label="catalogDirectPlants", value="4")]),
    ]
    location = ConnectedDirectoryPicker(labels, "plantLocation", entries, "room", lambda: None)
    location.change.emit("clicked")
    location.search.set_text("West")
    location.category.set_selected(location.filters.index("catalogNoPlants"))
    assert location.rows == [entries[0]]
    location.category.set_selected(location.filters.index("catalogZone"))
    location.search.set_text("b6")
    assert location.rows == [entries[1]] and location.current is entries[0]


def check_reading_suggestion(window):
    def workspace(screen, target, **edits):
        data = dict(operation="workspace", screen=screen, id=target)
        panel = window.engine.execute(data, threading.Event())["panel"]
        if edits:
            values = {field["key"]: field["value"] for field in panel["fields"]}
            result = window.engine.execute(data | dict(save=True, values=values | edits), threading.Event())
            assert result["status"] == 200
        return panel["rows"]

    plant = first_card(window).record["id"]
    workspace("newDevice", plant, name="Probe")
    device = next(row["id"] for row in workspace("plantDevices", plant) if row["screen"] == "device")
    assert all(row["screen"] != "desktopControl" for row in workspace("device", device))
    workspace("editDevice", device, kind="light")
    assert any(row["screen"] == "desktopControl" for row in workspace("device", device))
    assert any(row["screen"] == "desktopConnect" for row in workspace("desktopControl", device))
    control = WorkspaceWindow(window, "desktopConnect", device)
    wait(control)
    assert not control.fields["token"][1].get_visibility()
    assert not control.selection_ready(0)
    control.close()
    workspace("editDevice", device, kind="sensor")
    workspace("newChannel", device, name="Cell", unit="%", kind="battery", low="20")
    channel = next(row["id"] for row in workspace("device", device) if row["screen"] == "channel")
    workspace("reading", channel, value="12")
    for screen, target in (("readings", channel), ("readingReport", channel + ":7")):
        report = WorkspaceWindow(window, screen, target)
        wait(report)
        assert report.export_menu.get_visible() and not report.export.get_visible()
        choices = report.export_menu.get_popover().get_child()
        with patch("workspace.save_copy") as save:
            choices.get_last_child().emit("clicked")
            wait(report)
            pdf = save.call_args.args[2]
            assert pdf["name"].endswith(".pdf") and base64.b64decode(pdf["content"]).startswith(b"%PDF-")
            choices.get_first_child().emit("clicked")
            wait(report)
            csv = save.call_args.args[2]
            assert csv["name"].endswith(".csv") and b'"Cell"' in base64.b64decode(csv["content"])
            assert report.current["id"] == target and "format" not in report.current
        report.close()
    window.run(window.page)
    wait(window)

    def visit(button):
        button.emit("clicked")
        dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow)
                      and win.get_visible())
        wait(dialog)
        assert dialog.current["screen"] == "plantSuggestions" and dialog.current["id"] == plant
        row = dialog.rows.get_row_at_index(0)
        assert row.record["id"] == channel and row.record["label"] == "checkBattery"
        return dialog

    row = first_card(window)
    window.batch.toggle.set_active(True)
    assert not row.suggestion.get_sensitive()
    window.batch.toggle.set_active(False)
    assert row.suggestion.get_sensitive()
    visit(row.suggestion).close()
    wait(window)
    activate_first(window)
    assert window.plant_suggestion.get_visible()
    dialog = visit(window.plant_suggestion)
    for screen in ("channel", "acknowledge"):
        row = next(item for item in dialog.rows if item.record["screen"] == screen)
        dialog.rows.emit("row-activated", row)
        wait(dialog)
    dialog.save.emit("clicked")
    wait(dialog)
    dialog.close()
    wait(window)
    assert not window.plant_suggestion.get_visible()
    window.back.emit("clicked")
    wait(window)
    assert first_card(window).suggestion is None


def check_sensors(window):
    window.sensors.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, SensorWindow))
    with patch.dict(sys.modules, {"bleak": None}):
        dialog.scan.emit("clicked")
        wait(dialog)
        assert dialog.status.get_text() == window.labels["bleLinux"]
    device = SimpleNamespace(name="Probe")
    scanner = SimpleNamespace(discover=AsyncMock(side_effect=[
        PermissionError(), FileNotFoundError(), {}, {"test": (device, SimpleNamespace(local_name=None, rssi=-61))},
    ]))
    char = SimpleNamespace(properties=["read"])
    service = SimpleNamespace(get_characteristic=lambda _: char)
    client = AsyncMock()
    client.__aenter__.return_value.services = SimpleNamespace(get_service=lambda _: service)
    client.__aenter__.return_value.read_gatt_char.side_effect = [
        ConnectionError(), bytes.fromhex("85ff"), bytes.fromhex("7c12"), bytes([87]),
        bytes.fromhex("85ff"), bytes.fromhex("7c12"), bytes([82]), bytes([0]),
    ]
    driver = SimpleNamespace(BleakScanner=scanner, BleakClient=Mock(return_value=client))
    with patch.dict(sys.modules, {"bleak": driver, "bleak.exc": SimpleNamespace(BleakError=RuntimeError)}):
        for status in ("bleDenied", "bleMissing", "bleEmpty", "bleChoose"):
            dialog.scan.emit("clicked")
            wait(dialog)
            assert dialog.status.get_text() == window.labels[status]
        box = dialog.rows.get_first_child()
        read = box.get_first_child()
        read.emit("clicked")
        wait(dialog)
        assert dialog.status.get_text() == window.labels["bleLost"]
        read.emit("clicked")
        wait(dialog)
        assert "87 %" in box.get_last_child().get_text()
        assert dialog.timer is None
        dialog.repeat.set_active(True)
        context = GLib.MainContext.default()
        first_timer = dialog.timer
        # Run the actual GLib timeout without making the test sleep for a minute.
        context.find_source_by_id(first_timer).set_ready_time(0)
        deadline = time.monotonic() + 3
        while dialog.timer == first_timer:
            assert time.monotonic() < deadline
            context.iteration(False)
        wait(dialog)
        assert "82 %" in box.get_last_child().get_text()
        assert driver.BleakClient.call_args.args[0] is device and scanner.discover.await_count == 4
        second_timer = dialog.timer
        assert second_timer and context.find_source_by_id(second_timer)
        dialog.repeat.set_active(False)
        assert dialog.timer is None and not context.find_source_by_id(second_timer)
        read.emit("clicked")
        wait(dialog)
        assert not box.get_last_child().get_text()
        assert dialog.status.get_text() == window.labels["bleInvalid"]
        assert client.__aexit__.await_count == 4
        scanner.discover = AsyncMock(return_value={})
        dialog.scan.emit("clicked")
        dialog.scan.emit("clicked")
        wait(dialog)
        assert dialog.status.get_text() == window.labels["cancelled"]
        assert dialog.scan.get_sensitive()
    dialog.close()


def check_sharing(window):
    window.share.emit("clicked")
    dialog = window.sharing_window
    wait(dialog)

    def click(key):
        button = next((child for child in dialog.panel
                       if isinstance(child, Gtk.Button) and child.get_label() == window.labels[key]), None)
        assert button, f"Missing {key}"
        button.emit("clicked")
        wait(dialog)

    assert not window.sharing.site
    dialog.stack.set_visible_child_name("journal")
    wait(dialog)
    dialog.title.set_text("Observation")
    dialog.body.get_buffer().set_text("À vérifier")
    click("queueNote")
    assert dialog.message.get_text() == window.labels["sharingSaved"]
    assert dialog.panel.get_last_child().get_text() == "À vérifier"
    dialog.stack.set_visible_child_name("sharingDevices")
    wait(dialog)
    assert dialog.panel.get_last_child().get_text() == window.labels["sharingNoDevices"]

    # Run the live gateway only inside a dedicated, isolated network.
    if "--share" in sys.argv:
        import json
        import signal
        import socket
        import ssl
        from http.client import HTTPSConnection
        from account import read_qr

        dialog.stack.set_visible_child_name("sharingNetwork")
        wait(dialog)
        assert dialog.port.get_value_as_int() == 8420
        with socket.socket() as busy:
            busy.bind((dialog.address.get_selected_item().get_string(), 0))
            busy.listen()
            dialog.port.set_value(busy.getsockname()[1])
            click("sharingStart")
            assert dialog.message.get_text() == window.labels["sharingPortBusy"]
            assert not window.sharing.site
        dialog.port.set_value(8420)
        click("sharingStart")
        server = window.sharing
        assert server.site and server.origin.endswith(":8420")
        click("sharingJournalOnly")
        click("sharingCloseQR")
        click("sharingWithPlants")
        image = next(item for item in dialog.panel if isinstance(item, Gtk.Picture))
        qr = window.engine.directory / "qr.png"
        image.get_paintable().save_to_png(str(qr))
        link = read_qr(qr)["link"]
        qr.unlink()
        assert link.startswith(server.origin + "/#native-pairing=")
        trust = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        trust.load_verify_locations(cadata=server.authority.read_bytes())
        connection = HTTPSConnection(server.origin.removeprefix("https://"), context=trust, timeout=5)
        body = json.dumps({"code": link.split("=")[1], "label": "Companion"})
        connection.request("POST", "/api/v1/native/redeem", body, {"Content-Type": "application/json"})
        response = connection.getresponse()
        assert response.status == 201
        token = json.load(response)["data"]["token"]
        # Pause just this disposable child and check that its established connection recovers.
        server.child.send_signal(signal.SIGSTOP)
        try:
            connection.request("GET", "/api/v1/native/offline-sites", headers={"Authorization": "Bearer " + token})
        finally:
            server.child.send_signal(signal.SIGCONT)
        response = connection.getresponse()
        assert response.status == 200
        version = json.load(response)["data"]["version"]
        connection.request("GET", "/api/v1/native/offline-plants?version=" + version,
                           headers={"Authorization": "Bearer " + token})
        response = connection.getresponse()
        assert response.status == 200
        plant, = json.load(response)["data"]["plants"]
        assert plant["name"] == "Flora" and plant["strain"] == "Rose" and plant["phase"] == "planned"
        assert not any(plant[key] for key in ("canWater", "canMaintain", "canCopy", "canPhotograph"))
        dialog.stack.set_visible_child_name("sharingDevices")
        wait(dialog)
        click("sharingRename")
        name = next(child for child in dialog.panel if isinstance(child, Gtk.Entry))
        assert name.get_text() == "Companion"
        name.set_text("Téléphone de test")
        click("save")
        assert any(isinstance(child, Gtk.Label) and "Téléphone de test" in child.get_text() for child in dialog.panel)
        click("sharingHidePlants")
        headers = {"Authorization": "Bearer " + token}
        connection.request("GET", "/api/v1/native/offline-sites", headers=headers)
        restricted = json.load(connection.getresponse())["data"]["version"]
        assert restricted != version
        connection.request("GET", "/api/v1/native/offline-plants?version=" + restricted, headers=headers)
        assert not json.load(connection.getresponse())["data"]["plants"]
        assert not any(isinstance(child, Gtk.Button) and child.get_label() == window.labels["sharingGrantWorkspace"]
                       for child in dialog.panel)
        click("sharingGrantPlants")

        def workspace_enabled():
            connection.request("GET", "/api/v1/native/offline-sites", headers=headers)
            return json.load(connection.getresponse())["data"].get("workspaceEnabled", False)

        click("sharingGrantWorkspace")
        assert any(isinstance(child, Gtk.Label) and child.get_text() == window.labels["sharingWorkspaceHint"]
                   for child in dialog.panel)
        click("cancel")
        assert not workspace_enabled()
        click("sharingGrantWorkspace")
        click("sharingGrantWorkspace")
        assert workspace_enabled()
        click("sharingHidePlants")
        assert any(isinstance(child, Gtk.Label) and child.get_text() == window.labels["sharingHidePlantsWorkspaceHint"]
                   for child in dialog.panel)
        click("cancel")
        assert workspace_enabled()
        click("sharingHideWorkspace")
        click("sharingHideWorkspace")
        assert not workspace_enabled()
        click("sharingItems")
        click("back")
        click("sharingFiles")
        with tempfile.TemporaryDirectory() as folder:
            pdf = Path(folder) / "sample.pdf"
            pdf.write_bytes(b"%PDF-test")
            dialog.run("resources", id=dialog.host.manage(dialog.site[1], "view")["data"]["devices"][0]["id"],
                       kind="files", import_file=pdf)
            wait(dialog)
        click("sharingAdd")
        click("sharingRemove")
        click("back")
        click("sharingRevoke")
        click("sharingRevoke")
        connection.request("GET", "/api/v1/native/offline-sites", headers={"Authorization": "Bearer " + token})
        assert connection.getresponse().status == 401
        connection.close()
        dialog.close()
        assert window.sharing.site
        window.share.emit("clicked")
        dialog = window.sharing_window
        wait(dialog)
        previous = server.child
        click("sharingStop")
        assert not server.site and previous.poll() is not None
        click("sharingStart")
        assert server.site
        print("GTK HTTPS passed: port conflict, QR, pairing, helper resume, revocation, stop and restart")
    dialog.close()
    assert window.sharing_window is None


# The two transition hours cannot be selected as an unambiguous local deadline.
with patch.dict(os.environ, TZ="Europe/Paris"):
    time.tzset()
    for start, expected in (("2026-03-29 01:30", "2026-03-29 03:30"),
                            ("2026-10-25 01:30", "2026-10-25 03:00"),
                            ("2026-10-25 02:30", "2026-10-25 03:00"),
                            ("2026-12-31 23:15:12", "2027-01-01 00:15")):
        assert suggested_time(datetime.fromisoformat(start)) == datetime.fromisoformat(expected).timestamp()
    for change in (date(2026, 3, 29), date(2026, 10, 25)):
        try:
            reminder_time(change, 2, 30)
        except ValueError:
            pass
        else:
            raise AssertionError("Invalid local reminder time accepted")
    spring = reminder_time(date(2026, 3, 29), 0, 0)
    autumn = reminder_time(date(2026, 10, 25), 0, 0)
    assert days_late(spring, spring - 1) is None and days_late(spring, spring) == 0
    assert days_late(spring, spring + 23 * 3600000) == 1
    assert days_late(autumn, autumn + 24 * 3600000) == 0
    assert stage_deadline("1", date(2026, 3, 28)) - reminder_time(date(2026, 3, 28), 12, 0) == 23 * 3600000
    assert stage_deadline("1", date(2026, 10, 24)) - reminder_time(date(2026, 10, 24), 12, 0) == 25 * 3600000
    assert reminder_time(date(2026, 3, 29), 3, 30) - reminder_time(date(2026, 3, 29), 1, 30) == 3600000
time.tzset()

app = Gtk.Application(application_id="app.canabicultarr.test")
app.register()
with tempfile.TemporaryDirectory() as tmp:
    engine = Engine(Path(sys.argv[1]), Path(tmp) / "profil été")
    first = SitesWindow(app, engine)
    first.present()
    assert first.views.get_visible_child_name() == "choose"
    assert not engine.directory.exists()
    if sys.argv[2:] == ["--tools"]:
        check_image_tools(first)
        check_sensors(first)
        first.close()
        print("GTK: image gallery and simulated Bluetooth checks passed.")
        sys.exit(0)
    # Never use the desktop keyring or a live server in a local test.
    vault = Mock()
    vault.load.return_value = None
    with patch("connection.Keyring", return_value=vault):
        def server_dialog(parent):
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                for window in Gtk.Window.list_toplevels():
                    if isinstance(window, ConnectionWindow) and window.get_transient_for() == parent:
                        wait(window)
                        return window
                GLib.MainContext.default().iteration(False)
                time.sleep(0.005)
            raise TimeoutError("Server dialog did not open")

        first.server_choice.emit("clicked")
        dialog = server_dialog(first)
        dialog.close()
        assert first.views.get_visible_child_name() == "choose" and not first.start_server.exists()
        assert not (engine.directory / "profile.sqlite").exists()
        first.local_choice.emit("clicked")
        wait(first)
        assert first.status.get_text() == first.labels["empty"]
        first.settings.emit("clicked")
        first.server_choice.emit("clicked")
        dialog = server_dialog(first)
        origin = "https://server.example.test"
        dialog.address.set_text(origin + "/#mobile-pairing=" + "a" * 43)
        assert not dialog.submit.get_sensitive()
        dialog.address.set_text(origin + "/#native-pairing=" + "a" * 43)
        assert dialog.preview.get_text() == origin and dialog.submit.get_sensitive()
        vault.save.side_effect = OSError()
        with patch.object(engine, "connection", side_effect=[
            {"session": "disposable", "error": None}, {"error": None}
        ]) as call:
            dialog.submit.emit("clicked")
            wait(dialog)
            call.assert_called_with("revokeUnstored", session="disposable")
            assert dialog.message.get_text() == first.labels["keychainError"]
        assert not dialog.address.get_text()
        assert not first.start_server.exists()
        dialog.close()

        # A stale confirmation must carry the displayed revision, even if a newer sync completed.
        vault.load.return_value = "disposable"
        paused = dict(id="draft", attempts=2, site="North", title="Note", body="Text", occurredAt=1,
                      paused=True, error="operationConflict")
        journal = dict(lastSync=1, offline=False, targets=[], entries=[], drafts=[paused])
        media = dict(plants=[], careDrafts=[], truncated=False, uploads=[], files=[], partial=False, results=[
            dict(id=str(index), label=f"Report {index}") for index in range(5)
        ])
        stock = dict(enabled=True, truncated=False, balances=[dict(id="balance", version=3, label="Roll · 1 m")],
                     drafts=[dict(id="movement", attempts=1, paused=True, error="stockChanged", version=2,
                                  kind="issue", previous="2", quantity="1", label="Wire · 1 m")])
        state = dict(stock=stock, media=media, origin=origin, expiresAt="2030-01-03T00:00:00Z", pending=2,
                     pendingBreakdown={"pendingNotes": 1, "pendingStock": 1},
                     sites=["North"], truncated=False, journal=journal)
        with patch.object(engine, "connection", return_value={"state": state}) as call:
            first.server_choice.emit("clicked")
            dialog = server_dialog(first)
            assert first.start_server.is_file()

            def button(key="discard"):
                child = dialog.panel.get_first_child()
                while child:
                    if isinstance(child, Gtk.Button) and child.get_label() == first.labels[key]:
                        return child
                    child = child.get_next_sibling()
                raise AssertionError(f"Missing action: {key}")

            def choose(value):
                for picker in dialog.panel:
                    if isinstance(picker, Gtk.DropDown):
                        for index, option in enumerate(picker.get_model()):
                            if option.get_string() == value:
                                picker.set_selected(index)
                                return picker
                raise AssertionError(f"Missing choice: {value}")

            button().emit("clicked")
            call.assert_called_once_with("refresh", session="disposable")
            button().emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", journal=dict(kind="discard", id="draft", attempts=2))
            button("retryStock").emit("clicked")
            assert call.call_count == 2
            stock["availability"] = dict(depletedCount=1, locationCount=2, items=[
                dict(id=str(i), title=f"Roll {i} · {i} m", depleted=i == 0,
                     breakdown=f'{"Lower" if i == 10 else "Upper"} shelf · {i} m')
                for i in range(11)
            ])
            button("retryStock").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="retry", id="movement", attempts=1, version=2))
            assert not button("stockOut").get_sensitive()
            amount = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Entry)
                          and widget.get_placeholder_text() == first.labels["quantity"])
            amount.set_text("0,25")
            calls = call.call_count
            for control, kind in zip(dialog.tools, (ImageToolsWindow, SensorWindow, AboutWindow), strict=True):
                control.emit("clicked")
                tool = next(window for window in Gtk.Window.list_toplevels()
                            if isinstance(window, kind) and window.get_transient_for() == dialog)
                if isinstance(tool, ImageToolsWindow):
                    assert tool.ppfd.references is not first.light_references
                tool.close()
            assert amount.get_text() == "0,25" and call.call_count == calls
            section = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Expander)
                           and widget.get_label() == first.labels["stockReport"])
            section.set_expanded(True)
            body = section.get_child()
            rows = body.get_last_child()
            assert len(list(rows)) == 10
            rows.get_prev_sibling().get_last_child().emit("clicked")
            assert len(list(rows)) == 1 and "Lower shelf" in rows.get_first_child().get_text()
            query = next(widget for widget in body if isinstance(widget, Gtk.Entry))
            depleted = next(widget for widget in body if isinstance(widget, Gtk.CheckButton))
            query.set_text("LOWER")
            assert len(list(rows)) == 1
            depleted.set_active(True)
            assert not list(rows)
            query.set_text("")
            assert len(list(rows)) == 1 and "Roll 0" in rows.get_first_child().get_text()
            assert amount.get_text() == "0,25" and call.call_count == 3
            stock.pop("availability")
            assert not button("stockOut").get_sensitive() and not button("stockIn").get_sensitive()
            choose(stock["balances"][0]["label"])
            assert button("stockOut").get_sensitive()
            button("stockOut").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="issue", id="balance", version=3, quantity="0,25"))
            choices = [item for item in dialog.panel if isinstance(item, Gtk.CheckButton)]
            assert not button("download").get_sensitive()
            for item in choices[:4]:
                item.set_active(True)
            assert not choices[4].get_sensitive()
            choices[0].set_active(False)
            assert choices[4].get_sensitive()
            choices[4].set_active(True)
            button("download").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(kind="download", ids=["1", "2", "3", "4"]))

            media["plants"] = []
            media["locations"] = [dict(id="zone", name="West › Bench", facts=[dict(label="catalogReference", value="W1")])]
            media["strains"] = [dict(id="sample", name="Example", facts=[dict(label="catalogParents", value="A × B")])]
            dialog.directory()

            def shows_fact(value):
                return any(isinstance(row, Gtk.Box) and
                           any(isinstance(cell, Gtk.Label) and cell.get_text() == value for cell in row)
                           for box in dialog.panel if isinstance(box, Gtk.Box) for row in box)

            def directory_pickers():
                return [widget for widget in dialog.panel if isinstance(widget, ConnectedDirectoryPicker)]

            for picker in directory_pickers():
                picker.change.emit("clicked")
                picker.results.emit("row-activated", picker.results.get_row_at_index(0))
            assert shows_fact("A × B") and shows_fact("W1")
            dialog.directory()
            assert shows_fact("Example") and shows_fact("A × B")
            assert shows_fact("West › Bench") and shows_fact("W1")
            def linked_button(index):
                return directory_pickers()[index].get_next_sibling().get_last_child()

            assert not isinstance(linked_button(0), Gtk.Button)
            media["plants"] = [dict(id=str(n), version=1, label="Rose", category="active",
                                    strainId="sample" if n < 21 else "different",
                                    locationId="zone" if n == 21 else "child", facts=[],
                                    wateringDue=n == 21) for n in range(22)]
            dialog.directory()
            plants = next(widget for widget in dialog.panel if isinstance(widget, ConnectedPlantPicker))
            plants.results.emit("row-activated", plants.results.get_row_at_index(0))
            original = plants.current

            def linked_details():
                return [widget for widget in plants.get_next_sibling() if isinstance(widget, Gtk.Expander)]

            def read_details(caption):
                panel, = linked_details()
                assert panel.get_label() == first.labels[caption] and not panel.get_expanded()
                panel.set_expanded(True)
                return [row.get_last_child().get_text() for row in panel.get_child() if isinstance(row, Gtk.Box)]

            assert read_details("catalogPlantStrain") == ["Example", "A × B"]
            assert plants.current is original
            linked_details()[0].get_child().get_last_child().emit("clicked")
            assert plants.current is original and plants.browser.get_visible() and len(plants.rows) == 21
            assert not plants.deadlines.get_visible() and "Example" in plants.caption.get_text()
            plants.next.emit("clicked")
            assert len(list(plants.results)) == 1
            linked_button(1).emit("clicked")
            assert plants.page == 1 and plants.rows == [media["plants"][21]] and plants.current is original
            assert "W1" in plants.caption.get_text() and plants.deadlines.get_visible()
            assert linked_details()[0].get_expanded()
            plants.search.set_text("#0")
            assert not plants.rows
            plants.all_plants.emit("clicked")
            assert len(plants.rows) == 22 and not plants.scope.get_visible() and plants.current is original
            linked_button(0).emit("clicked")
            plants.reset.emit("clicked")
            assert len(plants.rows) == 22 and plants.current is original
            linked_button(1).emit("clicked")
            plants.results.emit("row-activated", plants.results.get_row_at_index(0))
            assert read_details("catalogPlantLocation") == ["West › Bench", "W1"]
            assert not any(isinstance(widget, Gtk.Button) for widget in linked_details()[0].get_child())
            assert dialog.directory_ids == {"strain": "sample", "plantLocation": "zone"}
            plants.choose(dict(id="unlinked", label="West › Bench", strainId="unknown"))
            assert not linked_details()
            media["plants"] = []
            dialog.directory()
            assert not isinstance(linked_button(1), Gtk.Button)
            directory_pickers()[0].clear.emit("clicked")
            assert not shows_fact("A × B") and shows_fact("W1")
            old = media["locations"]
            media["locations"] = []
            dialog.directory()
            media["locations"] = old
            dialog.directory()
            assert not shows_fact("W1")
            media["locations"] = media["strains"] = []
            media.update(catalogSyncedAt=1767398400000, catalogExpiresAt=1767484800000)
            media["overview"] = dict(
                summary=[dict(label="catalogPlants", value="1")], remaining=0,
                priorities=[dict(id="plant", label="Rose", reason=dict(label="connectedWatering"))],
            )
            media["plants"] = [dict(id="plant", label="Rose", version=3, canMaintain=False, accessLabels=["watering"],
                                    facts=[dict(label="plantLocation", value="West › Shelf", terms=[]),
                                           dict(label="nextStageTarget", terms=["maturation", "stageWeightRequired"]),
                                           dict(label="plannedWatering", terms=["plantWithFertilizer"]),
                                           dict(label="plantTraits", terms=["trait_triploid", "trait_f1"])],
                                    canWater=True, wateringDue=True, canAttach=False, waterLiters="1.5", products=[
                                        dict(id="item", name="Feed", dose="2", unit="ml",
                                             balances=[dict(id="bin", name="Room")])
                                    ])]
            dialog.directory()
            captions = [item.get_text() for item in dialog.panel if isinstance(item, Gtk.Label)]
            assert any(first.labels["pendingNotes"] in line and first.labels["pendingStock"] in line for line in captions)
            assert any(first.labels["catalogLastSync"] in line and timestamp(media["catalogSyncedAt"]) in line for line in captions)
            assert any(first.labels["catalogAccessUntil"] in line and timestamp(media["catalogExpiresAt"]) in line for line in captions)
            assert not button("watering").get_visible()

            def plant_picker():
                return next(widget for widget in dialog.panel if isinstance(widget, ConnectedPlantPicker))

            def choose_plant(label):
                browser = plant_picker()
                if not browser.browser.get_visible():
                    browser.change.emit("clicked")
                row = next(row for row in browser.results if row.entry["label"] == label)
                browser.results.emit("row-activated", row)
                assert not browser.browser.get_visible()

            dashboard = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Expander)
                             and widget.get_label() == first.labels["connectedDashboard"])
            dashboard.set_expanded(True)
            next(widget for widget in dashboard.get_child() if isinstance(widget, Gtk.Button)).emit("clicked")
            assert not dashboard.get_expanded() and plant_picker().current["id"] == "plant"
            del media["overview"]
            choose_plant("Rose")
            assert shows_fact("West › Shelf") and shows_fact(first.labels["watering"])
            assert shows_fact(first.labels["connectedWatering"] + " · " + first.labels["plantWithFertilizer"])
            assert shows_fact(first.labels["maturation"] + " · " + first.labels["stageWeightRequired"])
            assert not shows_fact(first.labels["plannedWatering"])
            assert button("watering").get_visible()
            assert not button("maintenance").get_visible() and not button("attach").get_visible()
            media["plants"][0]["canCopy"] = True
            media["plants"].append(dict(id="other", label="Other", version=1, canCopy=True))
            media["transfer"] = dict(id="plant", version=3, site="North", strain="Sample", incoming=52,
                                     duplicates=0, stages=2, createSite=False, createPlant=True,
                                     proof="plant-preview", conflict=False, completed=False,
                                     attachments=2, fileBytes=1025, excluded=1)
            dialog.directory()
            assert plant_picker().current["id"] == "plant"
            button("plantTransfer").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(kind="copyPlant", id="plant", version=3))
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            secret = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            secret.set_text("temporary archive")
            browser = plant_picker()
            browser.change.emit("clicked")
            browser.search.set_text("other")
            assert browser.current["id"] == "plant" and secret.get_text() == "temporary archive"
            browser.reset.emit("clicked")
            choose_plant("Other")
            assert not shows_fact("West › Shelf") and not shows_fact(first.labels["watering"])
            assert not report.get_visible() and not secret.get_text() and not confirm.get_sensitive()
            choose_plant("Rose")
            assert report.get_visible()
            secret.set_text("temporary archive")
            media.pop("transfer")
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(
                kind="copyPlant", id="plant", version=3, proof="plant-preview", backupPassword="temporary archive"))
            media["imports"] = dict(plants=[dict(id="local", name="Local")], truncated=False,
                                    locations=[dict(id="site", name="North")],
                                    strains=[dict(id="strain", name="Sample"), dict(id="other", name="Other")])
            media["transfer"] = dict(id="local", locationId="site", strainId="strain", site="North", strain="Sample",
                                     incoming=3, duplicates=0, stages=2, createSite=False, createPlant=True,
                                     proof="upload-preview", conflict=False, completed=False)
            dialog.directory()
            button("plantUploadPreview").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(
                kind="copyNewPlant", id="local", locationId="site", strainId="strain"))
            strain = next(widget for widget in dialog.panel if isinstance(widget, Gtk.DropDown)
                          and widget.get_selected_item().get_string() == "Sample")
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            secret = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            secret.set_text("temporary archive")
            strain.set_selected(2)
            assert not report.get_visible() and not secret.get_text() and not confirm.get_sensitive()
            choose("Sample")
            secret.set_text("temporary archive")
            media.pop("transfer")
            media.pop("imports")
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(
                kind="copyNewPlant", id="local", locationId="site", strainId="strain",
                proof="upload-preview", backupPassword="temporary archive"))
            assert not button("watering").get_visible()
            choose_plant("Rose")
            assert button("watering").get_visible()
            button("watering").emit("clicked")
            source = next(widget for widget in dialog.panel if isinstance(widget, Gtk.DropDown))
            dose = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Entry)
                        and widget.get_placeholder_text() == first.labels["careDose"])
            assert not dose.get_visible()
            source.set_selected(1)
            assert dose.get_visible() and dose.get_text() == "2"
            dose.set_text("2,5")
            button("careSave").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", media=dict(
                kind="watering", id="plant", version=3, liters="1.5", comment="",
                products=[dict(itemId="item", balanceId="bin", dose="2,5")]
            ))
            journal.update(targets=[dict(id="north", name="North"), dict(id="south", name="South")], drafts=[])
            state["pending"] = 0
            stock.update(canCopy=True, canUpload=True, drafts=[])
            button("refresh").emit("clicked")
            wait(dialog)
            assert not button("stockTransferPreview").get_sensitive()
            choose(stock["balances"][0]["label"])
            assert button("stockTransferPreview").get_sensitive()
            stock["transfer"] = dict(kind="copyToLocal", id="balance", version=3, incoming=2, duplicates=1, createItem=True,
                                     proof="stock-preview", conflict=False, completed=False)
            button("stockTransferPreview").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="copyToLocal", id="balance", version=3))
            stock["transfer"].update(kind="copyToServer", createItem=False, projection="3 → 2 m")
            button("stockUploadPreview").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="copyToServer", id="balance", version=3))
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            password = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            picker = next(widget for widget in dialog.panel if isinstance(widget, Gtk.DropDown)
                          and widget.get_selected_item().get_string() == stock["balances"][0]["label"])
            assert report.get_visible() and not confirm.get_sensitive()
            password.set_text("temporary secret")
            picker.set_selected(0)
            assert not report.get_visible() and not password.get_text() and not confirm.get_sensitive()
            assert not button("stockTransferPreview").get_sensitive()
            choose(stock["balances"][0]["label"])
            password.set_text("temporary secret")
            stock["transfer"] = None
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", stock=dict(
                kind="copyToServer", id="balance", version=3, proof="stock-preview", backupPassword="temporary secret"))
            stock.update(balances=[], localItems=[dict(id="source", name="Local roll")], importsTruncated=False,
                         importLocations=[dict(id="bin", name="Upper shelf"), dict(id="other", name="Lower shelf")])
            button("refresh").emit("clicked")
            wait(dialog)

            assert not button("stockUploadPreview").get_sensitive()
            choose("Local roll")
            assert not button("stockUploadPreview").get_sensitive()
            choose("Upper shelf")
            assert button("stockUploadPreview").get_sensitive()
            stock["transfer"] = dict(kind="copyNewStock", id="source", locationId="bin", version=1, incoming=2,
                                     duplicates=0, createItem=True, proof="item-proof", conflict=False, completed=False)
            button("stockUploadPreview").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="copyNewStock", id="source", locationId="bin"))
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            password = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            password.set_text("temporary secret")
            choose("Lower shelf")
            assert not report.get_visible() and not password.get_text()
            choose("Upper shelf")
            password.set_text("temporary secret")
            stock.update(transfer=None, importLocations=[])
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", stock=dict(
                kind="copyNewStock", id="source", locationId="bin", version=1, proof="item-proof",
                backupPassword="temporary secret"))
            choose("Local roll")
            assert not button("stockUploadPreview").get_sensitive()
            entry = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Entry)
                         and widget.get_placeholder_text() == first.labels["stockImportLocation"])
            entry.set_text(" First shelf ")
            assert button("stockUploadPreview").get_sensitive()
            stock["transfer"] = dict(kind="copyNewStock", id="source", locationName="First shelf", version=1,
                                     incoming=2, duplicates=0, createItem=True, proof="first", conflict=False, completed=False)
            button("stockUploadPreview").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    stock=dict(kind="copyNewStock", id="source", locationName="First shelf"))
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            password = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            password.set_text("temporary secret")
            stock.update(transfer=None, localItems=[])
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", stock=dict(
                kind="copyNewStock", id="source", locationName="First shelf", version=1, proof="first",
                backupPassword="temporary secret"))
            journal["transfer"] = dict(kind="copyToLocal", siteId="north", site="North", incoming=1,
                                       duplicates=0, conflicts=0, proof="preview", completed=False, createSite=True)
            button("copyToLocal").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", journal=dict(kind="copyToLocal", siteId="north"))
            report = next(widget for widget in dialog.panel if isinstance(widget, Gtk.Box) and
                          any(isinstance(child, Gtk.Entry) and not child.get_visibility() for child in widget))
            password = next(child for child in report if isinstance(child, Gtk.Entry))
            confirm = next(child for child in report if isinstance(child, Gtk.Button))
            assert not confirm.get_sensitive()
            password.set_text("temporary secret")
            assert confirm.get_sensitive()
            choose("South")
            assert not report.get_visible() and not password.get_text()
            choose("North")
            password.set_text("temporary secret")
            confirm.emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", journal=dict(
                kind="copyToLocal", siteId="north", proof="preview", backupPassword="temporary secret"))
            journal.update(creatingFirstSite=True, transfer=None,
                           targets=[dict(id="first", name="One"), dict(id="other", name="Two")])
            button("refresh").emit("clicked")
            wait(dialog)
            hidden = {first.labels[key] for key in ("queueNote", "copyToLocal", "copyToServer")}
            assert not any(isinstance(widget, Gtk.Button) and widget.get_label() in hidden for widget in dialog.panel)
            assert dialog.note_site == "first"
            choose("Two")
            button("copyToNewSite").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable", journal=dict(kind="copyToNewSite", siteId="other"))

            # A draft must not be sent to a different site after a permissions change.
            journal.update(creatingFirstSite=False, targets=[dict(id="other", name="Two")])
            dialog.note_title, dialog.note_body = "Test", "Saved draft"
            dialog.directory()
            assert button("queueNote").get_sensitive()
            journal.update(targets=[dict(id="first", name="One")])
            dialog.directory()
            assert not button("queueNote").get_sensitive() and not button("copyToServer").get_sensitive()
            assert dialog.note_site is None and dialog.note_body == "Saved draft"
            choose("One")
            assert button("queueNote").get_sensitive()
            button("queueNote").emit("clicked")
            wait(dialog)
            call.assert_called_with("refresh", session="disposable",
                                    journal=dict(kind="add", siteId="first", title="Test", body="Saved draft"))
            check_connected_workspace(dialog, button, call)
            dialog.close()
            restored = SitesWindow(app, engine)
            restored.present()
            assert restored.views.get_visible_child_name() == "choose"
            resumed = server_dialog(restored)
            assert resumed.state["origin"] == origin
            resumed.close()
            restored.close()
    first.local_choice.emit("clicked")
    wait(first)
    assert not first.start_server.exists()
    first.name.set_text(" Étage ")
    first.action.emit("clicked")
    wait(first)
    assert first.sites.get_row_at_index(0).get_child().get_text() == "Étage"
    assert not first.buttons[2].get_sensitive()
    first.name.set_text("étage")
    first.name.emit("activate")
    wait(first)
    assert first.status.get_text() == first.labels["locations.errors.nameTaken"]
    select_first = activate_first

    check_sensors(first)
    check_appearance(first)
    check_image_tools(first)
    check_workspace(first, "home")
    first.inventory.emit("clicked")
    wait(first)
    assert first.status.get_text() == first.labels["emptyStock"]
    assert not first.workspace.get_visible()
    assert first.stock_options.get_visible() and not first.decimals.get_sensitive()
    first.name.set_text("Wire")
    first.unit.set_selected(first.units.index("m"))
    assert first.decimals.get_selected() == 3 and first.decimals.get_sensitive()
    first.action.emit("clicked")
    wait(first)
    item = first.sites.get_row_at_index(0).record
    assert (item["name"], item["unit"], item["decimals"]) == ("Wire", "m", 3)

    def move_stock(*deltas):
        for delta in deltas:
            result = engine.execute(dict(operation="moveStock", itemId=item["id"], delta=delta), threading.Event())
            assert result["status"] == 201

    move_stock(2375, -125)
    first.buttons[1].emit("clicked")
    wait(first)
    assert first.sites.get_row_at_index(0).get_child().get_last_child().get_text() == "2.250 m"
    first.stock_bar.low.set_active(True)
    wait(first)
    assert not list(first.sites) and first.status.get_text() == first.labels["emptyWorkspace"]
    first.stock_bar.low.set_active(False)
    wait(first)
    first.open_stock_workspace("item", item["id"])
    editor = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow))
    wait(editor)
    editor.fields["minimum"][1].set_text("2,25")
    editor.save.emit("clicked")
    wait(editor)
    editor.close()
    wait(first)
    first.stock_bar.low.set_active(True)
    wait(first)
    assert first.sites.get_row_at_index(0).record["minimum"] == 2250
    select_first(first)
    assert first.action.get_visible() and first.direction.get_visible()
    assert first.sites.get_row_at_index(0).get_child().get_last_child().get_text() == "-0.125 m"
    assert first.sites.get_row_at_index(0).record["detail"] == "2.375 m → 2.250 m"
    assert first.sites.get_row_at_index(1).get_child().get_last_child().get_text() == "+2.375 m"
    first.direction.set_selected(1)
    first.name.set_text("2,251")
    first.action.emit("clicked")
    wait(first)
    assert first.status.get_text() == first.labels["insufficientStock"]
    first.name.set_text("0,250")
    first.action.emit("clicked")
    wait(first)
    assert first.stock_balance.get_text().endswith("2.000 m")
    assert first.sites.get_row_at_index(0).get_child().get_last_child().get_text() == "-0.250 m"
    assert first.workspace.get_label() == first.labels["stockByLocation"]
    check_workspace(first, "stockPlaces")
    assert first.stock_balance.get_text().endswith("2.250 m")
    assert first.sites.get_row_at_index(0).get_child().get_last_child().get_text() == "+0.250 m"
    first.workspace.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow))
    wait(dialog)
    shelf = next(row for row in dialog.rows if row.record["name"] == "Shelf")
    assert shelf.record["detail"] == "0.500 m"
    dialog.rows.emit("row-activated", shelf)
    wait(dialog)
    kind = dialog.fields["kind"][1]
    kind.set_selected(kind.values.index("issue"))
    quantity = dialog.fields["quantity"][1]
    quantity.set_text("0.501")
    dialog.save.emit("clicked")
    wait(dialog)
    assert dialog.status.get_text() == first.labels["insufficientStock"]
    quantity.set_text("0.250")
    dialog.save.emit("clicked")
    wait(dialog)
    assert next(row for row in dialog.rows if row.record["name"] == "Shelf").record["detail"] == "0.250 m"
    dialog.close()
    wait(first)
    assert first.stock_balance.get_text().endswith("2.000 m")

    # A second writer can shift page 2 without changing the balance.
    for _ in range(8):
        move_stock(1, -1)
    first.buttons[1].emit("clicked")
    wait(first)
    assert first.buttons[2].get_sensitive()
    move_stock(100, -100)
    first.buttons[2].emit("clicked")
    wait(first)
    assert first.page == 1 and first.sites.get_row_at_index(0).record["detail"] == "2.100 m → 2.000 m"
    first.buttons[2].emit("clicked")
    wait(first)
    assert first.page == 2 and list(first.sites)[-1].record["detail"] == "0.000 m → 2.375 m"
    first.back.emit("clicked")
    wait(first)
    assert first.heading.get_text() == first.labels["inventory"] and first.stock_bar.low.get_active()
    first.stock_bar.search.set_text("Not found")
    first.stock_bar.search.emit("activate")
    first.stock_bar.search.set_text("Shelf")
    wait(first)
    assert first.sites.get_row_at_index(0).record["id"] == item["id"]
    first.back.emit("clicked")
    wait(first)
    assert first.heading.get_text() == first.labels["title"]
    assert first.action.get_visible()

    first.settings.emit("clicked")
    first.host_choice.emit("clicked")
    wait(first)
    assert first.hint.get_text() == first.labels["modeHostNext"]
    select_first(first)
    wait(first.sharing_window)
    assert first.sharing_window.site[0] == "Étage"
    assert not first.sharing.site and not first.parents
    first.sharing_window.close()

    select_first(first)
    first.action.emit("clicked")
    editor = first.editor
    editor.strain.set_text("Rose")
    editor.name.set_text("Flora")
    editor.zone.set_text("West")
    editor.save.emit("clicked")
    wait(editor)
    assert editor.status.get_text() == first.labels["invalidLocation"]
    editor.room.set_text("North")
    editor.save.emit("clicked")
    wait(editor)
    wait(first)
    row = first_card(first)
    assert row.record["name"] == "Flora"
    assert first.dashboard.values["planned"].get_text() == "1"
    assert first.dashboard.group_locations.get_active()
    header = first.dashboard.strips[0].heading.get_child()
    assert first.dashboard.strips[0].more is None
    title = header.get_first_child().get_next_sibling().get_text()
    assert "North" in title and "West" in title
    assert header.get_last_child().get_prev_sibling().get_text() == "1"
    strip = first.dashboard.strips[0]
    strip.heading.set_active(False)
    assert not strip.scroll.get_visible()
    first.batch.toggle.set_active(True)
    assert strip.scroll.get_visible() and not strip.heading.get_sensitive()
    first.batch.all.emit("clicked")
    assert strip.get_selected_children() == [row]
    first.batch.toggle.set_active(False)
    assert not strip.scroll.get_visible() and strip.heading.get_sensitive()
    first.run(1)
    wait(first)
    strip = first.dashboard.strips[0]
    assert not strip.scroll.get_visible()
    strip.heading.set_active(True)
    first.batch.toggle.set_active(True)
    first.batch.all.emit("clicked")
    first.dashboard.group_locations.set_active(False)
    wait(first)
    assert not first.batch.toggle.get_active() and not first.sites.get_selected_rows()
    assert first.sites.get_row_at_index(0).get_header() is None
    first.dashboard.group_locations.set_active(True)
    wait(first)
    check_workspace(first, "site")
    first.dashboard.counters["active"].set_active(True)
    wait(first)
    assert first.sites.get_row_at_index(0) is None and first.status.get_text() == first.labels["noMatches"]
    first.dashboard.clear()
    wait(first)
    first.batch.toggle.set_active(True)
    first.batch.all.emit("clicked")
    assert len(first.dashboard.strips[0].get_selected_children()) == 1
    assert not first.batch.care.get_visible()
    first.batch.operations.get_first_child().get_next_sibling().emit("clicked")
    dialog = first.batch.dialog
    dialog.fields.stage.set_selected(STAGES.index("growth") + 1)
    dialog.fields.duration.set_text("0")
    dialog.save.emit("clicked")
    assert dialog.status.get_text() == first.labels["invalidStageDays"]
    dialog.fields.duration.set_text("5")
    assert dialog.fields.deadline.get_text()
    dialog.fields.stage.set_selected(STAGES.index("archived") + 1)
    assert not dialog.fields.duration.get_visible() and not dialog.fields.deadline.get_visible()
    dialog.close()
    first.batch.operations.get_first_child().emit("clicked")
    dialog = first.batch.dialog
    dialog.room.set_text("South")
    dialog.save.emit("clicked")
    wait(dialog)
    wait(first)
    assert not first.batch.toggle.get_active()
    assert first_card(first).record["room"] == "South"
    heading = first.dashboard.strips[0].heading.get_child()
    assert first.labels["noZone"] in heading.get_first_child().get_next_sibling().get_text()
    first.edit_plant(first_card(first).record)
    first.editor.zone.set_text("East")
    first.editor.save.emit("clicked")
    wait(first.editor)
    wait(first)
    assert first_card(first).record["zone"] == "East"
    check_sharing(first)
    check_connected_plant_browser(first.labels)
    check_connected_directory_browser(first.labels)
    check_reading_suggestion(first)
    select_first(first)
    check_workspace(first, "plant")
    first.strains.emit("clicked")
    catalog = first.catalog
    wait(catalog)
    assert catalog.fields["strain"].get_text() == "Rose"
    catalog.fields["isF1"].set_active(True)
    catalog.fields["isTriploid"].set_active(True)
    catalog.fields["theoreticalYield"].set_text("22,5")
    catalog.save.emit("clicked")
    wait(catalog)
    assert first.labels["trait_f1"] in first.plant_context.get_text()
    assert first.labels["trait_triploid"] in first.plant_context.get_text()
    cycle = schedule(first, "cycle")
    assert cycle.current == "planned"
    cycle.stage_fields.stage.set_selected(STAGES.index("planned") + 1)
    cycle.change_stage()
    assert cycle.status.get_text() == first.labels["sameStage"]
    cycle.stage_fields.stage.set_selected(STAGES.index("sowing") + 1)
    cycle.stage_fields.duration.set_text("0")
    cycle.change_stage()
    assert cycle.status.get_text() == first.labels["invalidStageDays"]
    cycle.stage_fields.duration.set_text("3")
    preview = cycle.stage_fields.deadline.get_text()
    assert preview.startswith(first.labels["stageDue"])
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == "sowing"
    assert cycle.rows.get_row_at_index(0).get_child().get_last_child().get_text() == preview
    cycle.close()
    wait(first)
    tasks = schedule(first, "reminders")
    task = tasks.rows.get_row_at_index(0).get_child()
    assert task.get_first_child().get_text().endswith(first.labels["sowing"])
    source = task.get_last_child().get_prev_sibling().get_text()
    assert first.labels["cycleReminder"] in source and first.labels["sowing"] in source
    tasks.close()
    cycle = schedule(first, "cycle")
    cycle.stage_fields.stage.set_selected(STAGES.index("growth") + 1)
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == "growth"
    cycle.close()

    wait(first)
    reminders = schedule(first, "reminders")
    assert reminders.rows.get_row_at_index(0) is None
    tomorrow = GLib.DateTime.new_now_local().add_days(1)
    reminders.fields.day.calendar.select_day(tomorrow)
    reminders.fields.hour.set_value(12)
    reminders.fields.minute.set_value(30)
    reminders.fields.name.set_text("Observation")
    reminders.fields.name.emit("activate")
    wait(reminders)
    assert reminders.rows.get_row_at_index(0).get_child().get_first_child().get_text() == "Observation"
    reminders.close()
    sample = Path(tmp) / "photo.png"
    sample.write_bytes(base64.b64decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    ))
    photo = sample.read_bytes()
    first.name.set_text("Observation")
    receipt = Path(tmp) / "receipt.pdf"
    receipt.write_bytes(b"%PDF-1.4")
    invalid = Path(tmp) / "broken.png"
    invalid.write_bytes(b"not an image")
    with patch.object(Gtk.FileChooserNative, "new") as picker:
        first.attach.emit("clicked")
        chooser = picker.return_value
        chooser.set_select_multiple.assert_called_once_with(True)
        chooser.get_files.return_value = [Gio.File.new_for_path(str(p)) for p in (receipt, sample, invalid)]
        chooser.connect.call_args.args[1](chooser, Gtk.ResponseType.ACCEPT)
    wait(first)
    assert first.selection.get_visible() and len(first.entry_files) == 3
    first.add_entry_files([sample] * 8)
    wait(first)
    assert first.status.get_text() == first.labels["entryFilesLimit"]
    first.action.emit("clicked")
    wait(first)
    assert first.status.get_text() == first.labels["entryFilesInvalid"]
    assert first.name.get_text() == "Observation" and len(first.entry_files) == 3
    first.file_rows.get_last_child().get_last_child().emit("clicked")
    assert [name for name, _ in first.entry_files] == [receipt.name, sample.name]
    first.action.emit("clicked")
    wait(first)
    assert not first.entry_files and not first.selection.get_visible()
    assert first.sites.get_row_at_index(0).record["note"] == "Observation"
    sample.unlink()
    helper = first.sharing.child
    first.close()
    if "--share" in sys.argv:
        assert helper and helper.wait(timeout=5) is not None

    second = SitesWindow(app, engine)
    second.present()
    wait(second)
    assert second.views.get_visible_child_name() == "local"
    assert second.sites.get_row_at_index(0).get_child().get_text() == "Étage"
    notification_site = second.sites.get_row_at_index(0).record["id"]
    second.library.emit("clicked")
    wait(second)
    second.photo_search.set_text("before")
    second.photo_search.emit("activate")
    second.photo_search.set_text("daylight")
    wait(second)
    assert second.photo_term == "daylight" and second.status.get_text() == second.labels["noMatchingPhotos"]
    daylight = Path(tmp) / "daylight.png"
    daylight.write_bytes(photo)
    import_photo(second, daylight)
    assert second.status.get_text() == second.labels["photoImported"]
    assert not second.photo_search.get_text()
    second.photo_search.set_text("daylight")
    second.photo_search.emit("activate")
    wait(second)
    imported = second.photos.get_child_at_index(0).record
    assert imported["name"] == daylight.name and not second.photos.get_child_at_index(1)
    with patch("sites.thumbnail", return_value=None):
        second.photo_refresh.emit("clicked")
        wait(second)
        assert not second.photos.get_child_at_index(0).zoom.get_sensitive()
    second.back.emit("clicked")
    wait(second)
    agenda = schedule(second, "agenda")
    row = agenda.rows.get_row_at_index(0).get_child()
    assert "Flora #" in row.get_first_child().get_next_sibling().get_text()
    assert second.labels["manualReminder"] in row.get_last_child().get_prev_sibling().get_text()
    alerts = second.alerts
    assert not alerts.enabled and alerts.timer is None
    agenda.alert_toggle.set_active(True)
    wait(alerts)
    agenda = check_notification_service(alerts, agenda)
    due = alerts.deadline
    assert due and alerts.timer and alerts.preference.is_file()
    agenda = check_site_alerts(second, agenda, notification_site, due)
    # Advance only the notification clock. No system settings or desktop alerts in tests.
    with patch("reminder_alerts.now_ms", return_value=due), patch.object(alerts, "notify") as notify:
        # A save just before the timer callback must not skip the task that just fell due.
        alerts.refresh()
        alerts.refresh()
        wait(alerts)
        notify.assert_called_once()
        alerts.refresh()
        wait(alerts)
        notify.assert_called_once()
        assert alerts.timer is None
    agenda.alert_toggle.set_active(False)
    assert not alerts.preference.exists()
    agenda.alert_toggle.set_active(True)
    wait(alerts)
    assert alerts.deadline == due
    with patch("reminder_alerts.now_ms", return_value=due), patch.object(alerts, "notify") as notify:
        with patch.object(engine, "execute", side_effect=OSError("Temporary read failure")):
            GLib.source_remove(alerts.timer)
            assert not alerts.tick()
            wait(alerts)
            assert alerts.problem == "localAlertsError" and alerts.timer
            notify.assert_not_called()
        with patch.object(engine, "execute", wraps=engine.execute) as read:
            GLib.source_remove(alerts.timer)
            assert not alerts.tick()
            wait(alerts)
            notify.assert_called_once()
            assert alerts.timer is None and alerts.problem is None
            assert read.call_count == 1, read.call_count
        agenda.alert_toggle.set_active(False)
        agenda.alert_toggle.set_active(True)
        wait(alerts)
        notify.assert_called_once()
    # A full page of simultaneous deadlines represents one alert, even with more tasks beyond it.
    later = due + 60000
    pages = [{"data": [{"dueAt": due}] * 20, "hasNext": True},
             {"data": [{"dueAt": later}], "hasNext": False}]
    with patch("reminder_alerts.now_ms", return_value=due - 1) as clock, patch.object(
            engine, "execute", side_effect=pages) as read, patch.object(alerts, "notify") as notify:
        alerts.refresh()
        clock.return_value = due
        wait(alerts)
        notify.assert_called_once()
        assert alerts.timer and read.call_count == 1
        clock.return_value = due + 15000
        GLib.source_remove(alerts.timer)
        assert not alerts.tick()
        wait(alerts)
        assert read.call_args.args[0]["from"] == due + 1 and alerts.deadline == later
        notify.assert_called_once()
    with patch.object(engine, "execute", return_value={"error": "storageUnavailable"}) as read:
        alerts.refresh()
        wait(alerts)
        assert alerts.timer
        agenda.alert_toggle.set_active(False)
        assert alerts.timer is None and not alerts.pending
        read.reset_mock()
        agenda.alert_toggle.set_active(True)
        wait(alerts)
        for _ in range(3):
            GLib.source_remove(alerts.timer)
            assert not alerts.tick()
            wait(alerts)
        assert alerts.timer is None and read.call_count == 4
    agenda.load(1)
    wait(agenda)
    wait(alerts)
    assert alerts.problem is None and alerts.deadline == due and alerts.timer
    agenda.day_button.calendar.select_day(tomorrow)
    wait(agenda)
    selected = agenda.day
    assert len(agenda.calendar.buttons) == 7
    assert agenda.calendar.buttons[selected].get_child().get_text().endswith("\n1")
    agenda.calendar.mode.set_selected(1)
    wait(agenda)
    assert len(agenda.calendar.buttons) in (28, 35, 42)
    assert agenda.calendar.buttons[selected].get_active()
    agenda.history.set_active(True)
    wait(agenda)
    assert agenda.day == selected and agenda.calendar.buttons[selected].get_active()
    assert second.labels["agendaActivityCount"] in agenda.calendar.buttons[selected].get_tooltip_text()
    assert agenda.status.get_text() == second.labels["emptyAgendaHistory"]
    assert not agenda.alert_controls.get_visible() and alerts.deadline == due
    agenda.planned.set_active(True)
    wait(agenda)
    assert agenda.day == selected and agenda.calendar.mode.get_selected() == 1
    assert agenda.alert_controls.get_visible() and alerts.deadline == due
    agenda.calendar.buttons[selected].emit("clicked")
    wait(agenda)
    assert agenda.day is None
    agenda.calendar.buttons[selected].emit("clicked")
    wait(agenda)
    assert agenda.day == selected
    actions = agenda.rows.get_row_at_index(0).get_child().get_last_child()
    actions.get_first_child().emit("clicked")
    fields = agenda.editor.get_child().get_first_child()
    assert fields.name.get_text() == "Observation" and fields.due() == due
    fields.name.set_text("Discarded")
    agenda.editor.close()
    assert not agenda.editor and alerts.deadline == due
    actions.get_first_child().emit("clicked")
    fields = agenda.editor.get_child().get_first_child()
    assert fields.name.get_text() == "Observation"
    fields.name.set_text(" ")
    fields.name.emit("activate")
    wait(agenda)
    assert agenda.editor and agenda.editor.get_sensitive() and alerts.deadline == due
    fields.day.calendar.select_day(tomorrow.add_days(1))
    fields.hour.set_value(10)
    fields.name.set_text("Moved")
    changed = fields.due()
    agenda.editor.get_child().get_last_child().get_last_child().emit("clicked")
    wait(agenda)
    wait(alerts)
    assert not agenda.editor and alerts.deadline == changed and alerts.timer
    assert agenda.status.get_text() == second.labels["emptyDay"]
    agenda.clear.emit("clicked")
    wait(agenda)
    moved = agenda.rows.get_row_at_index(0).get_child()
    assert moved.get_first_child().get_text() == "Moved"
    moved.get_last_child().get_last_child().emit("clicked")
    wait(agenda)
    assert agenda.status.get_text() == second.labels["emptyReminders"]
    wait(alerts)
    assert alerts.deadline is None and alerts.timer is None
    agenda.choose_day(date.today())
    wait(agenda)
    agenda.history.set_active(True)
    wait(agenda)
    activities = []
    while row := agenda.rows.get_row_at_index(len(activities)):
        box = row.get_child()
        assert isinstance(box.get_last_child(), Gtk.Label)
        assert not box.get_last_child().get_text().startswith(second.labels["overdue"])
        assert second.labels["manualReminder"] not in box.get_last_child().get_text()
        title = box.get_first_child()
        activities.append((title.get_text(), title.get_next_sibling().get_text()))
    assert (second.labels["agendaCompleted"], "Moved") in activities
    agenda.alert_toggle.set_active(False)
    agenda.close()
    select_first(second)
    assert not second.sharing.site
    site_id = second.parents[0][1]
    assert second.sharing.manage(site_id, "view")["data"]["notes"][0]["body"] == "À vérifier"
    assert first_card(second).record["stage"] == "growth"
    select_first(second)
    pending = schedule(second, "reminders")
    assert pending.status.get_text() == second.labels["emptyReminders"]
    pending.close()
    entry = second.sites.get_row_at_index(0)
    assert entry.record["note"] == "Observation"
    check_journal_photo(entry)
    second.sites.emit("row-activated", entry)
    review = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(review)
    assert review.current["screen"] == "entryReview"
    links = {row.record["id"] for row in review.rows if row.record.get("screen") == "entryFile"}
    assert len(links) == 2 and entry.record["documentId"] in links
    review.close()
    wait(second)
    second.files.emit("clicked")
    wait(second)
    assert {row.record["id"] for row in second.sites} == links
    assert all(not row.record.get("path") for row in second.sites)
    second.photos_only.set_active(True)
    wait(second)
    document = second.photos.get_child_at_index(0)
    assert document.record["id"] == entry.record["documentId"]
    assert document.zoom.get_sensitive()
    document.zoom.emit("clicked")
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview))
    wait(preview)
    assert preview.filename.get_text() == document.record["name"]
    assert preview.picture.get_paintable() is not None and not preview.link.get_visible()
    preview.dismiss.emit("clicked")
    assert not preview.get_visible() and second.photos_only.get_active()
    with patch("sites.save_copy") as save:
        document.export.emit("clicked")
        wait(second)
        assert base64.b64decode(save.call_args.args[2]["content"]) == photo
    second.choose_photo.emit("clicked")
    wait(second)
    available = second.photos.get_child_at_index(0)
    assert available.record["id"] == imported["id"] and not second.photos.get_child_at_index(1)
    available.zoom.emit("clicked")
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.link.is_visible() and preview.link.get_sensitive()
    preview.link.emit("clicked")
    wait(second)
    assert second.status.get_text() == second.labels["photoLinked"] and second.photos_only.get_active()
    assert {tile.record["id"] for tile in second.photos} == {imported["id"], document.record["id"]}
    second.choose_photo.emit("clicked")
    wait(second)
    assert second.status.get_text() == second.labels["noAvailablePhotos"]
    second.back.emit("clicked")
    wait(second)
    sample.write_bytes(photo)
    import_photo(second, sample)
    assert second.status.get_text() == second.labels["photoImported"]
    assert second.photos.get_child_at_index(2) is not None
    second.files.emit("clicked")
    wait(second)
    assert not second.photos_only.get_active()
    assert second.sites.get_row_at_index(0).record["id"] == entry.record["id"]
    second.back.emit("clicked")
    wait(second)
    assert first_card(second).record["strain"] == "Rose"
    strain_path = Path(tmp) / "rose.png"
    strain_path.write_bytes(photo)
    inherited = check_strain_photos(second, strain_path, imported)
    location_path = Path(tmp) / "greenhouse.png"
    location_path.write_bytes(photo)
    check_location_photos(second, location_path)
    second.back.emit("clicked")
    wait(second)
    check_explorer(second, tmp)
    second.settings.emit("clicked")
    assert second.backup.get_sensitive()
    second.backup.emit("clicked")
    dialog = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, BackupWindow))
    wait(dialog)
    archive = Gio.File.new_for_path(str(Path(tmp) / "profile.cana"))
    dialog.password.grab_focus()
    dialog.password.set_text("Échantillon-🌳")
    dialog.start(archive, "export")
    cancel_focused = dialog.get_focus() == dialog.close_action
    wait(dialog)
    assert cancel_focused
    assert dialog.message.get_text() == second.labels["backupSaved"]
    assert not dialog.password.get_text()
    original = Path(archive.get_path()).read_bytes()
    dialog.password.set_text("Échantillon-🌳")
    dialog.start(archive, "verify")
    wait(dialog)
    assert dialog.message.get_text() == second.labels["backupVerified"]
    assert not dialog.password.get_text() and dialog.stats.get_visible()
    assert int(dialog.stats.get_first_child().get_first_child().get_text()) > 0
    dialog.password.set_text("Incorrect-🌳🌳🌳")
    dialog.start(archive, "verify")
    wait(dialog)
    assert dialog.message.get_text() == second.labels["backupInvalid"]
    assert not dialog.stats.get_visible()
    assert Path(archive.get_path()).read_bytes() == original
    with patch("backup_window.BackupVault") as vault:
        dialog.password.set_text("Échantillon-🌳")
        dialog.configure("scheduleDaily")
        wait(dialog)
        assert dialog.message.get_text() == second.labels["backupScheduleEnabled"]
        vault.return_value.save.assert_called_once_with("Échantillon-🌳")
        vault.return_value.load.reset_mock()
        dialog.configure("scheduleTick")
        wait(dialog)
        vault.return_value.load.assert_not_called()
        dialog.configure("scheduleOff")
        wait(dialog)
        assert dialog.message.get_text() == second.labels["backupScheduleStopped"]
        vault.return_value.remove.assert_called_once()
        saved = next((second.engine.directory / "automatic-backups").glob("*.cana"))
        exported = Gio.File.new_for_path(str(Path(tmp) / "scheduled.cana"))
        dialog.start(exported, f"scheduleCopy:{saved.stem}")
        wait(dialog)
        assert dialog.message.get_text() == second.labels["backupSaved"]
        assert Path(exported.get_path()).read_bytes() == saved.read_bytes()
    dialog.close()
    second.close()

    target = SitesWindow(app, Engine(Path(sys.argv[1]), Path(tmp) / "copy"))
    target.present()
    dialog = BackupWindow(target)
    dialog.present()
    wait(dialog)
    dialog.password.set_text("Échantillon-🌳")
    dialog.start(archive, "restore")
    wait(dialog)
    assert dialog.message.get_text() == target.labels["backupRestored"]
    dialog.close()
    product = target.engine.execute(dict(operation="createItem", name="Zinc", unit="ml", decimals=2),
                                    threading.Event())["data"][0]
    target.engine.execute(dict(operation="moveStock", itemId=product["id"], delta=100), threading.Event())
    target.local_choice.emit("clicked")
    wait(target)
    select_first(target)
    select_first(target)
    copied = target.sites.get_row_at_index(0)
    assert copied.record["id"] == entry.record["id"]
    check_journal_photo(copied)
    target.files.emit("clicked")
    wait(target)
    target.photos_only.set_active(True)
    wait(target)
    photos = [row.record["id"] for row in target.photos]
    assert len(photos) == 4 and inherited in photos and photos.count(imported["id"]) == 1
    target.files.emit("clicked")
    wait(target)
    target.care_kind.set_selected(target.care_keys.index("maintenance"))
    target.care_detail.set_text("Inspection")
    select_product(target)
    target.supplies[0].quantity.set_text("2,1")
    target.care_kind.set_selected(target.care_keys.index("wateringPlain"))
    assert not target.supplies and not target.care_detail.get_text()
    target.care_kind.set_selected(target.care_keys.index("maintenance"))
    assert target.care_detail.get_text() == "Inspection" and target.supplies[0].quantity.get_text() == "2,1"
    target.action.emit("clicked")
    wait(target)
    assert target.status.get_text() == target.labels["insufficientStock"]
    target.supplies[0].quantity.set_text("0,5")
    target.action.emit("clicked")
    wait(target)
    assert target.care_kind.get_selected() == 0
    assert "Inspection" in target.sites.get_row_at_index(0).record["note"]
    assert "1.500 m" in target.care_items[0]["name"]
    target.care_kind.set_selected(target.care_keys.index("wateringWithFertilizer"))
    target.care_detail.set_text("2")
    select_product(target)
    target.supplies[0].per_liter.set_active(False)
    target.supplies[0].quantity.set_text("1")
    select_product(target)
    assert not target.care_item.get_visible()
    target.supplies[1].remove_button.emit("clicked")
    assert target.care_item.get_visible()
    select_product(target)
    target.supplies[1].quantity.set_text("0,5")
    assert target.supplies[1].total.get_visible()
    assert target.supplies[1].total.get_text().endswith(("1.0", "1,0"))
    target.care_detail.set_text("1")
    assert target.supplies[1].total.get_text().endswith(("0.5", "0,5"))
    target.care_detail.set_text("2")
    target.action.emit("clicked")
    wait(target)
    assert not target.supplies
    assert target.care_hint.get_visible() and target.care_hint.get_text() == target.labels["wateringNextPlain"]
    assert target.care_keys[:2] == ["localNote", "wateringPlain"] and target.care_kind.get_selected() == 0
    watering = target.sites.get_row_at_index(0)
    assert "Zinc · 0.5 ml/L → 1.00 ml" in watering.record["note"]
    assert target.labels["wateringWithFertilizer"] in labels_in(watering)
    assert any("Zinc · 0.5 ml/L → 1.00 ml" in text for text in labels_in(watering))
    assert len(target.care_items) == 1 and "0.500 m" in target.care_items[0]["name"]
    target.back.emit("clicked")
    wait(target)
    target.batch.toggle.set_active(True)
    target.batch.all.emit("clicked")
    assert target.batch.care.get_visible() and all(button.get_visible() for button in target.batch.care)
    target.batch.care.get_first_child().emit("clicked")
    water = target.batch.dialog
    wait(water)
    assert water.fields["caption"][1].get_text() == target.labels["wateringPlain"]
    water.close()
    assert target.batch.toggle.get_active()
    target.batch.care.get_last_child().emit("clicked")
    maintenance = target.batch.dialog
    wait(maintenance)
    maintenance.fields["caption"][1].set_text("Visite")
    maintenance.fields["detail"][1].set_text("Contrôle")
    maintenance.save.emit("clicked")
    wait(maintenance)
    wait(target)
    assert not target.batch.toggle.get_active()
    select_first(target)
    assert "Visite · Contrôle" in target.sites.get_row_at_index(0).record["note"]

    target.care_kind.set_selected(target.care_keys.index("maintenance"))
    target.care_detail.set_text("Review")
    cycle = schedule(target, "cycle")
    destination = "planned" if cycle.current != "planned" else "growth"
    result = target.engine.execute(dict(operation="workspace", screen="newStagePath", id=cycle.current,
                                       save=True, values=dict(name="Review", target=destination, order="1", requiresHarvestWeight="true")),
                                   threading.Event())
    assert result["status"] == 200
    cycle.stage_actions.emit("clicked")
    actions = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(actions)
    choice = next(row for row in actions.rows if row.record["screen"] == "applyStagePath")
    actions.rows.emit("row-activated", choice)
    wait(actions)
    assert actions.current["screen"] == "applyStagePath" and actions.save.get_visible()
    actions.fields["harvestWeightGrams"][1].set_text("10,25")
    actions.save.emit("clicked")
    wait(actions)
    wait(cycle)
    assert actions.closed and cycle.current == destination
    labels = [label.get_text() for label in cycle.rows.get_row_at_index(0).get_child()]
    assert "Review" in labels and any("10.25" in label for label in labels)
    cycle.close()
    wait(target)
    assert target.care_warning.get_visible() and target.care_keys == ["localNote"]
    target.action.emit("clicked")
    assert not target.pending and target.care_detail.get_text() == "Review"
    rules = WorkspaceWindow(target, "rules", "")
    rules.present()
    wait(rules)
    rules.rows.emit("row-activated", next(row for row in rules.rows if row.record["screen"] == "newStage"))
    wait(rules)
    after = rules.fields["after"][1]
    assert after.values[after.get_selected()] == "growth"
    icons = rules.fields["icon"][1]
    icons.set_selected(icons.values.index("bell"))
    assert not rules.fields["watering"][1].get_active() and not rules.fields["maintenance"][1].get_active()
    rules.fields["maintenance"][1].set_active(True)
    rules.fields["name"][1].set_text("Rest")
    rules.fields["days"][1].set_text("2")
    rules.fields["reminder"][1].set_text("Check")
    rules.save.emit("clicked")
    wait(rules)
    assert rules.current["screen"] == "rules" and "Rest" in rules.stage_names.values()
    rules.close()
    wait(target)
    cycle = schedule(target, "cycle")
    fields = cycle.stage_fields
    index = fields.keys.index("growth") + 1
    key = fields.keys[index]
    assert fields.titles[key] == "Rest"
    fields.stage.set_selected(index + 1)
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == key
    assert any(label.get_text().endswith("Rest") for label in cycle.rows.get_row_at_index(0).get_child())
    cycle.close()
    wait(target)
    assert target.care_keys == ["localNote", "maintenance"] and not target.care_warning.get_visible()
    assert target.care_kind.get_selected() == 1 and target.care_detail.get_text() == "Review"

    product = target.engine.execute(dict(operation="createItem", name="Blend", unit="ml", decimals=3),
                                    threading.Event())["data"][0]
    target.engine.execute(dict(operation="moveStock", itemId=product["id"], delta=1000), threading.Event())
    config = dict(operation="workspace", screen="item", id=product["id"], save=True,
                  values=dict(kind="stockFertilizer", location="", minimum="0"))
    assert target.engine.execute(config, threading.Event())["status"] in (200, 201)
    rules = WorkspaceWindow(target, "rule", key)
    rules.present()
    wait(rules)
    rules.fields["watering"][1].set_active(True)
    rules.fields["waterLiters"][1].set_text("1,5")
    rules.save.emit("clicked")
    wait(rules)
    assert rules.fields["waterLiters"][1].get_text() == "1.5"
    rules.rows.emit("row-activated", next(row for row in rules.rows if row.record["screen"] == "wateringProducts"))
    wait(rules)
    rules.rows.emit("row-activated", next(row for row in rules.rows if row.record["screen"] == "newWateringProduct"))
    wait(rules)
    choices = rules.fields["product"][1]
    choices.set_selected(choices.values.index(product["id"]))
    rules.fields["dose"][1].set_text("0,25")
    rules.save.emit("clicked")
    wait(rules)
    assert any(row.record["screen"] == "wateringProduct" for row in rules.rows)
    rules.close()
    wait(target)
    target.care_kind.set_selected(target.care_keys.index("wateringPlain"))
    assert target.care_detail.get_text() == "1.5" and not target.supplies
    target.care_detail.set_text("2")
    target.care_kind.set_selected(target.care_keys.index("wateringWithFertilizer"))
    line, = target.supplies
    assert target.care_detail.get_text() == "1.5" and line.quantity.get_text() == "0.25"
    assert line.per_liter.get_active() and line.total.get_text().endswith(("0.375", "0,375"))
    line.quantity.set_text("0,4")
    target.care_kind.set_selected(target.care_keys.index("wateringPlain"))
    assert target.care_detail.get_text() == "2" and not target.supplies
    target.care_kind.set_selected(target.care_keys.index("wateringWithFertilizer"))
    assert target.supplies[0].quantity.get_text() == "0,4"
    target.supplies[0].remove_button.emit("clicked")
    target.care_kind.set_selected(target.care_keys.index("maintenance"))
    assert target.care_detail.get_text() == "Review" and not target.supplies
    assert not target.care_hint.get_visible()
    target.care_kind.set_selected(target.care_keys.index("wateringWithFertilizer"))
    assert not target.supplies
    target.engine.execute(dict(operation="moveStock", itemId=product["id"], delta=-1000), threading.Event())
    target.run(1)
    wait(target)
    assert target.care_warning.get_visible() and target.care_warning.get_text() == target.labels["wateringStockMissing"]
    target.care_kind.set_selected(target.care_keys.index("wateringPlain"))
    assert not target.care_warning.get_visible()

    def open_form(window, screen):
        window.rows.emit("row-activated", next(row for row in window.rows if row.record["screen"] == screen))
        wait(window)

    assert target.care_hint.get_visible()
    rules = WorkspaceWindow(target, "rules", "")
    rules.present()
    wait(rules)
    open_form(rules, "wateringSettings")
    modes = rules.fields["mode"][1]
    assert modes.values[modes.get_selected()] == "alternate"
    modes.set_selected(modes.values.index("fertilizer"))
    rules.save.emit("clicked")
    wait(rules)
    rules.close()
    wait(target)
    assert not target.care_hint.get_visible()
    assert target.care_keys[:3] == ["localNote", "wateringWithFertilizer", "wateringPlain"]
    assert target.care_kind.get_selected() == 2 and target.care_detail.get_text() == "2"

    target.engine.execute(dict(operation="moveStock", itemId=product["id"], delta=1000), threading.Event())
    rules = WorkspaceWindow(target, "rule", key)
    rules.present()
    wait(rules)
    open_form(rules, "wateringProducts")
    open_form(rules, "newFertilizerPeriod")
    unit = rules.fields["unit"][1]
    unit.set_selected(unit.values.index("percent"))
    rules.fields["name"][1].set_text("First half")
    assert rules.fields["start"][1].get_text() == "0"
    rules.fields["end"][1].set_text("50")
    rules.save.emit("clicked")
    wait(rules)
    open_form(rules, "fertilizerPeriod")
    open_form(rules, "newWateringProduct")
    choices = rules.fields["product"][1]
    choices.set_selected(choices.values.index(product["id"]))
    rules.fields["dose"][1].set_text("0,5")
    rules.save.emit("clicked")
    wait(rules)
    assert rules.current["screen"] == "fertilizerPeriod"
    rules.close()
    wait(target)
    target.reset_care()
    target.run(1)
    wait(target)
    target.care_kind.set_selected(target.care_keys.index("wateringWithFertilizer"))
    line, = target.supplies
    assert line.quantity.get_text() == "0.5"
    rules = WorkspaceWindow(target, "rule", key)
    rules.present()
    wait(rules)
    rules.fields["flushDays"][1].set_text("2")
    rules.save.emit("clicked")
    wait(rules)
    rules.close()
    wait(target)
    assert "wateringWithFertilizer" not in target.care_keys
    assert target.care_warning.get_text() == target.labels["stageCareUnavailable"]
    target.care_kind.set_selected(target.care_keys.index("wateringPlain"))
    assert target.care_warning.get_visible() and target.care_warning.get_text() == target.labels["wateringFlush"]
    assert not target.supplies and target.care_detail.get_text() == "1.5"
    target.care_kind.set_selected(target.care_keys.index("maintenance"))
    assert not target.care_warning.get_visible()

    def local(operation, **query):
        response = target.engine.execute(dict(operation=operation, **query), threading.Event())
        assert response["status"] in (200, 201), response["error"]
        return response["data"]

    pot = local("createItem", name="Clay", unit="pc", decimals=0)[0]["id"]
    local("moveStock", itemId=pot, delta=1)
    local("workspace", screen="item", id=pot, save=True, values=dict(kind="stockPot", minimum="", location=""))
    inventory = WorkspaceWindow(target, "item", pot)
    inventory.present()
    wait(inventory)
    open_form(inventory, "potCapacity")
    inventory.fields["liters"][1].set_text("2,5")
    inventory.save.emit("clicked")
    wait(inventory)
    assert any(row.record["detail"] == "2.5 L" for row in inventory.rows)
    inventory.close()
    wait(target)
    cycle = schedule(target, "cycle")
    cycle.stage_actions.emit("clicked")
    actions = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(actions)
    open_form(actions, "repot")
    assert actions.fields["caption"][1].get_text() == target.labels["repot"]
    for field, selected in (("pot", pot), ("stage", "growth")):
        choices = actions.fields[field][1]
        choices.set_selected(choices.values.index(selected))
    actions.save.emit("clicked")
    wait(actions)
    wait(cycle)
    assert actions.closed and cycle.current == "growth"
    assert local("getItem", itemId=pot)[0]["balance"] == 0
    cycle.close()
    wait(target)
    target.workspace.emit("clicked")
    manage = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(manage)
    assert any(row.record["label"] == "currentPot" and "2.5 L" in row.record["name"] for row in manage.rows)
    open_form(manage, "repot")
    for field, selected in (("pot", "remove"), ("previous", "return")):
        choices = manage.fields[field][1]
        choices.set_selected(choices.values.index(selected))
    manage.save.emit("clicked")
    wait(manage)
    assert manage.current["screen"] == "plant" and not any(row.record["label"] == "currentPot" for row in manage.rows)
    assert local("getItem", itemId=pot)[0]["balance"] == 1
    manage.close()
    wait(target)
    cycle = schedule(target, "cycle")
    fields = cycle.stage_fields
    fields.stage.set_selected(fields.keys.index("curing") + 1)
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == "curing"
    cycle.stage_actions.emit("clicked")
    actions = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(actions)
    weight = actions.fields["harvestWeightGrams"][1]
    weight.set_text("3")
    choices = actions.fields["stage"][1]
    choices.set_selected(choices.values.index("growth"))
    assert not weight.get_parent().get_visible() and not weight.get_text()
    actions.close()
    wait(cycle)
    fields.stage.set_selected(fields.keys.index("maturation") + 1)
    assert cycle.weight.get_visible()
    cycle.weight.set_text("0")
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == "curing" and cycle.status.get_text() == target.labels["harvestWeightInvalid"]
    cycle.weight.set_text("15,2")
    cycle.change_stage()
    wait(cycle)
    assert cycle.current == "maturation" and not cycle.weight.get_visible()
    assert any("15.20" in label.get_text() for label in cycle.rows.get_row_at_index(0).get_child())
    cycle.close()
    wait(target)
    report = WorkspaceWindow(target, "overview", target.parents[0][1])
    report.present()
    wait(report)
    open_form(report, "harvestPeriods")
    open_form(report, "harvestReport")
    assert report.export.get_visible() and report.search.get_visible()
    group = next(row for row in report.rows if row.record["screen"] == "harvestPlants")
    assert group.record["detail"] == "15.20" and group.record["harvestCount"] == 1
    assert target.labels["harvestedPlant"] in group.get_child().get_first_child().get_last_child().get_text()
    open_form(report, "harvestPlants")
    assert report.export.get_visible() and not report.search.get_visible()
    listed = next(row.record for row in report.rows if row.record["screen"] == "plant")
    assert listed["id"] == target.parents[-1][1] and listed["detail"] == "15.20"
    open_form(report, "plant")
    assert any(row.record["label"] == "harvestWeightGrams" for row in report.rows)
    report.close()
    wait(target)
    report = WorkspaceWindow(target, "overview", target.parents[0][1])
    report.present()
    wait(report)
    overview = next(row for row in report.rows if row.record["screen"] == "locationReport")
    total = overview.record["locationCounts"]["total"]
    metrics = overview.get_child().get_first_child().get_last_child()
    assert total and any(target.labels["locationDue"] in metric.get_text() for metric in metrics)
    open_form(report, "locationReport")
    assert report.export.get_visible() and report.search.get_visible()
    totals = [row.record["locationCounts"]["total"] for row in report.rows if row.record["screen"] == "locationPlants"]
    assert sum(totals) == total
    open_form(report, "locationPlants")
    assert report.export.get_visible() and report.search.get_visible()
    open_form(report, "plant")
    assert report.current["screen"] == "plant"
    report.close()
    wait(target)
    local("workspace", screen="plantSettings", id=target.parents[-1][1], save=True,
          values={"days": "3", "reminder": "Review this stage"})
    report = WorkspaceWindow(target, "overview", target.parents[0][1])
    report.present()
    wait(report)
    deadlines = next(row for row in report.rows if row.record["screen"] == "stageDeadlines")
    assert deadlines.record["deadlineCounts"]["upcoming"] > 0
    metrics = deadlines.get_child().get_first_child().get_last_child()
    assert any(target.labels["connectedWeek"] in metric.get_text() for metric in metrics)
    open_form(report, "stageDeadlines")
    assert report.export.get_visible() and report.search.get_visible()
    expected = next(row for row in report.rows if row.record["id"] == target.parents[-1][1])
    assert "Review this stage" in expected.record["detail"] and not expected.record["warning"]
    report.rows.emit("row-activated", expected)
    wait(report)
    assert report.current["screen"] == "plant" and report.current["id"] == target.parents[-1][1]
    report.close()
    wait(target)
    site_id = target.parents[0][1]
    sample = local("createPlant", siteId=site_id, strain="Sample strain", room="East")[0]["id"]
    local("recordStage", plantId=sample, stage="growth")
    report = WorkspaceWindow(target, "overview", site_id)
    report.present()
    wait(report)
    group = next(row.record for row in report.rows if row.record["screen"] == "activeStrains")
    assert group["activeStrainCount"] > 0 and group["name"]
    open_form(report, "activeStrains")
    assert report.export.get_visible() and report.search.get_visible()
    group = next(row for row in report.rows if row.record["name"] == "Sample strain")
    share = group.record["strainShare"]
    assert share["active"] == 1
    bar = group.get_child().get_first_child().get_last_child()
    assert bar.get_fraction() == 1 / share["total"]
    report.rows.emit("row-activated", group)
    wait(report)
    assert report.export.get_visible() and report.search.get_visible()
    open_form(report, "plant")
    assert report.current["id"] == sample
    report.close()
    wait(target)
    report = WorkspaceWindow(target, "overview", site_id)
    report.present()
    wait(report)
    summary = next(row for row in report.rows if row.record["screen"] == "stageReport")
    slices = summary.record["stageDistribution"]
    active = sum(item["count"] for item in slices)
    growth = next(item["count"] for item in slices if item["stage"] == "growth")
    legend = summary.get_child().get_first_child().get_last_child()
    assert any(target.labels["growth"] in entry.get_last_child().get_text() for entry in legend)
    open_form(report, "stageReport")
    assert report.export.get_visible() and not report.search.get_visible()
    group = next(row for row in report.rows if row.record["label"] == "growth")
    assert group.get_child().get_first_child().get_last_child().get_fraction() == growth / active
    report.rows.emit("row-activated", group)
    wait(report)
    assert report.export.get_visible() and report.search.get_visible()
    plant = next(row for row in report.rows if row.record["id"] == sample)
    report.rows.emit("row-activated", plant)
    wait(report)
    assert report.current["screen"] == "plant" and report.current["id"] == sample
    report.close()
    wait(target)
    # Both sites share a date. Opening a notification must return to the global schedule.
    target.back.emit("clicked")
    wait(target)
    assert target.depth == 1 and target.parents[0][1] == site_id
    other = local("createSite", name="West")[0]["id"]
    peer = local("createPlant", siteId=other, strain="Sample strain")[0]["id"]
    day = date(2025, 1, 21)
    when = reminder_time(day, 10, 0)
    for plant, label in ((sample, "On site"), (peer, "Elsewhere")):
        local("addReminder", plantId=plant, label=label, dueAt=when)
        local("addEntry", plantId=plant, note=label, occurredAt=when)
    local("addReminder", plantId=sample, label="Next task", dueAt=when + 86_400_000)
    scoped = schedule(target, "agenda")
    scoped.choose_day(day)
    wait(scoped)
    assert scoped.calendar.buttons[day].get_child().get_text().endswith("\n1")
    assert scoped.rows.get_row_at_index(0).get_child().get_first_child().get_text() == "On site"
    assert not scoped.rows.get_row_at_index(1) and not scoped.alert_controls.get_visible()
    scoped.history.set_active(True)
    wait(scoped)
    assert scoped.calendar.buttons[day].get_child().get_text().endswith("\n1")
    assert scoped.rows.get_row_at_index(0).get_child().get_first_child().get_next_sibling().get_text() == "On site"
    scoped.planned.set_active(True)
    wait(scoped)
    scoped.rows.get_row_at_index(0).get_child().get_last_child().get_last_child().emit("clicked")
    wait(scoped)
    assert scoped.status.get_text() == target.labels["emptyDay"]
    scoped.close()
    wait(target)
    refreshed = next(row.record for strip in target.dashboard.strips for row in strip if row.record["id"] == sample)
    assert refreshed["nextReminder"] == "Next task"
    scoped = schedule(target, "agenda")
    target.present_agenda()
    wait(scoped)
    assert scoped.alert_controls.get_visible() and scoped.planned.get_active()
    scoped.choose_day(day)
    wait(scoped)
    assert scoped.calendar.buttons[day].get_child().get_text().endswith("\n1")
    assert scoped.rows.get_row_at_index(0).get_child().get_first_child().get_text() == "Elsewhere"
    assert not scoped.rows.get_row_at_index(1)
    scoped.close()
    wait(target)
    review = WorkspaceWindow(target, "plantHistory", sample)
    review.present()
    wait(review)
    open_form(review, "entryReview")
    open_form(review, "entryCorrect")
    review.fields["note"][1].get_buffer().set_text("On site at 10")
    review.fields["reason"][1].get_buffer().set_text("Time confirmed")
    review.save.emit("clicked")
    wait(review)
    assert review.current["screen"] == "entryReview"
    assert review.rows.get_row_at_index(0).record["detail"] == "On site at 10"
    open_form(review, "entryLibrary")
    photo = next(row for row in review.rows if row.record["id"].endswith(":" + imported["id"]))
    review.rows.emit("row-activated", photo)
    wait(review)
    review.fields["confirm"][1].set_active(True)
    review.save.emit("clicked")
    wait(review)
    assert review.current["screen"] == "entryReview"
    open_form(review, "entryFile")
    preview = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, PhotoPreview) and win.get_visible())
    wait(preview)
    assert preview.picture.get_paintable() is not None
    preview.close()
    review.close()
    wait(target)
    check_plant_batch_pages(target, local, site_id)
    check_strain_scope(target, local, site_id)
    sample = local("createPlant", siteId=site_id, name="Disposable plant", strain="Rose")[0]["id"]
    target.dashboard.search.set_text("Disposable plant")
    target.dashboard.search.emit("activate")
    wait(target)
    activate_first(target)
    assert target.parents[-1][1] == sample
    target.workspace.emit("clicked")
    manager = next(win for win in Gtk.Window.list_toplevels() if isinstance(win, WorkspaceWindow) and win.get_visible())
    wait(manager)
    open_form(manager, "removeLocalPlant")
    assert not manager.save.get_sensitive()
    manager.fields["confirm"][1].set_active(True)
    assert manager.save.get_sensitive()
    manager.save.emit("clicked")
    wait(manager)
    wait(target)
    assert manager.closed and target.depth == 1 and not target.dashboard.strips
    assert not local("listPlants", siteId=site_id, search="Disposable plant")
    target.close()
print("GTK passed: confirmed plant removal, multi-page plant selection, site and global schedules, measurement PDF and CSV, overview PDF, overview layout, daily activity, plants by stage, active strains, stage deadlines, location totals, harvest totals, harvest weight, custom actions, mode choice, canceled pairing, profile and host selection, pairing, failed-save revocation, conflict confirmation, create, duplicate feedback, plant, stages, repotting from cycle and plant, custom stage creation and selection, reminders, schedule, desktop alerts, journal, photo, reopen and back")

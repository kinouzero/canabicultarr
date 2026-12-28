"""Black-box test of the packaged Linux C API inside docker_sync.sh's disposable server."""

import base64
import csv
import ctypes as c
import io
import hashlib
import json
import signal
import sqlite3
import subprocess
import time
from contextlib import closing
from http.server import BaseHTTPRequestHandler, HTTPServer
from multiprocessing import get_context
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Thread

from docker_gateway import gateway, web_account


engine = c.CDLL("/tmp/engine.so")
engine.cana_v1_free.argtypes = [c.c_void_p]
engine.cana_v1_free.restype = None
engine.cana_v1_execute.argtypes = [c.c_char_p, c.c_char_p, c.c_void_p, c.c_void_p]
engine.cana_v1_connection.argtypes = [c.c_char_p, c.c_char_p]
engine.cana_v1_connection_photo.argtypes = [c.c_char_p, c.c_char_p, c.c_void_p, c.c_int32]
engine.cana_v1_execute.restype = engine.cana_v1_connection.restype = c.c_void_p
engine.cana_v1_connection_photo.restype = c.c_void_p


def call(root, operation, *, local=False, photo=None, expected_error=None, **fields):
    root = bytes(root)
    request = json.dumps({"operation": operation, **fields}).encode()
    if local:
        ptr = engine.cana_v1_execute(root, request, None, None)
    elif photo is not None:
        ptr = engine.cana_v1_connection_photo(root, request, photo, len(photo))
    else:
        ptr = engine.cana_v1_connection(root, request)
    assert ptr, operation
    try:
        reply = json.loads(c.string_at(ptr))
        assert reply.get("error") == expected_error, (operation, reply.get("error"))
        return reply
    finally:
        engine.cana_v1_free(ptr)


def interrupt_upload(gateway, refresh, photo):
    plant, = refresh(media={"kind": "gallery"})["media"]["plants"]
    assert plant["canMaintain"] and plant["canAttach"]
    gateway.offline = True
    queued = refresh(media={
        "kind": "maintenance", "id": plant["id"], "version": plant["version"],
        "maintenanceType": "Inspection", "comment": "Contrôle",
    }, photo=photo)
    assert queued["accepted"] and queued["pending"] == 1
    draft, = queued["media"]["careDrafts"]
    assert draft["attached"] and not gateway.uploads
    gateway.offline = False
    gateway.lose_upload = True
    interrupted = refresh()
    assert not gateway.lose_upload and interrupted["pending"] == 1, interrupted["issue"]
    saved, = interrupted["media"]["careDrafts"]
    assert saved["id"] == draft["id"] and saved["attached"] and saved["retryAt"]


def interrupt_download(gateway, directory, session, document, block):
    # Closing the connection before SQLite commits may legitimately restart the whole file.
    stopped = Event()

    def pause(stream, payload):
        stream.write(payload[:block + 8192])
        stopped.wait(20)

    database, = directory.glob("server-*/profile.sqlite")
    client = get_context("spawn").Process(target=call, args=(directory, "refresh"), kwargs={
        "session": session, "media": {"kind": "download", "ids": [document]},
    })
    gateway.partial_download = pause
    client.start()
    try:
        deadline = time.monotonic() + 15
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
            while client.is_alive() and time.monotonic() < deadline:
                if db.execute("SELECT 1 FROM file_part WHERE file_id = ? AND start_at = 0", (document,)).fetchone():
                    break
                time.sleep(0.05)
            else:
                raise AssertionError("The client did not persist the first block")
    finally:
        if client.is_alive():
            client.kill()
        client.join(5)
        stopped.set()
        gateway.partial_download = None
    assert client.exitcode == -signal.SIGKILL


def resume_download(gateway, directory, session, refresh, photo):
    original, replay = gateway.uploads
    assert replay == original
    file, = refresh(media={"kind": "findFiles"})["media"]["results"]
    assert file["id"] == original
    # Cut inside the second 256 KiB block. Only the complete block may survive.
    block = 256 * 1024
    assert len(photo) > block + 8192
    interrupt_download(gateway, directory, session, original, block)
    gateway.offline = True
    partial = refresh(media={"kind": "export", "id": original})
    assert partial["media"]["partial"]
    assert not partial["media"]["export"] and partial["issue"] == "fileUnavailable"
    gateway.offline = False
    resumed = refresh(media={"kind": "resume"})
    assert not resumed["media"]["partial"] and not resumed["issue"]
    etag = '"' + hashlib.sha256(photo).hexdigest() + '"'
    assert gateway.downloads == [(None, None, 200), (f"bytes={block}-", etag, 206)], gateway.downloads
    gateway.offline = True
    copy = refresh(media={"kind": "export", "id": original})["media"]["export"]
    assert base64.b64decode(copy["content"], validate=True) == photo
    gateway.offline = False
    print("Photo upload replayed once. Download resumed after process termination and verified offline.", flush=True)
    return original


class ControlCatalog(BaseHTTPRequestHandler):
    """Expose a read-only switch on the acceptance container's private loopback."""

    def do_GET(self):
        if self.path != "/api/states":
            self.send_error(404)
            return
        self.respond([{"entity_id": "switch.fixture", "state": "off",
                       "attributes": {"friendly_name": "Test switch"}}])

    def respond(self, rows):
        body = json.dumps(rows).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path == "/api/template":
            self.respond([{"entity_id": "switch.fixture", "device_id": "fixture", "name": "Test switch"}])
            return
        self.server.command_attempted = True
        self.send_error(405)


def offline_reminder(root, session, other, other_session, gateway):
    def page(screen, target="", values=None, peer=False):
        request = dict(screen=screen, id=target, save=values is not None, values=values or {})
        response = call(other if peer else root, "workspace", session=other_session if peer else session,
                        workspace=request)["record"]
        assert response["status"] == 200, (screen, response.get("error"))
        return response.get("panel")

    def only(panel, screen):
        row, = [row for row in panel["rows"] if row["screen"] == screen]
        return row["id"]

    assert only(page("serverHome"), "serverOfflineLibrary") == ""
    plant = only(page("serverPlantList"), "serverPlant")
    assert only(page("serverPlant", plant), "serverPlantReminders") == plant
    listing = page("serverPlantReminders", plant)
    prepared = page("serverOfflinePrepare", only(listing, "serverOfflinePrepare"))
    assert only(prepared, "serverAddReminder") == plant
    gateway.offline = True
    try:
        form = page("serverAddReminder", plant)
        assert any(row["label"] == "offlineWorkspace" for row in form["rows"])
        values = {field["key"]: field["value"] for field in form["fields"]}
        page("serverAddReminder", plant, {**values, "name": "Review my notes"})
        only(page("serverOfflineQueue"), "serverOfflineChange")
    finally:
        gateway.offline = False
    state = call(root, "refresh", session=session)["state"]
    assert not state["error"] and state["pending"] == 0
    reminder = only(page("serverReminders", peer=True), "serverReminder")
    detail = page("serverReminder", reminder, peer=True)
    assert detail["subject"] == "Review my notes"
    remove = only(detail, "serverRemoveReminder")
    assert page("serverRemoveReminder", remove, peer=True)["fields"][0]["value"] == "false"
    page("serverRemoveReminder", remove, {"confirm": "true"}, peer=True)
    assert not any(row["screen"] == "serverReminder" for row in page("serverPlantReminders", plant)["rows"])
    print("Paired clients verified offline form preparation, replay and confirmed removal.", flush=True)


def connected_workspace(root, session, other, other_session, gateway):
    # The two clients share a quota, including requests made while preparing the offline reminder.
    # Wait before entering the native client, outside its HTTP timeout.
    def wait_for_workspace():
        calls = gateway.workspace_calls
        if len(calls) == calls.maxlen:
            delay = calls[0] + 61 - time.monotonic()
            if delay > 0:
                time.sleep(delay)

    def open_panel(screen, identifier="", values=None, expected=200, peer=False, photo=None):
        request = dict(screen=screen, id=identifier, save=values is not None, values=values or {})
        for attempt in range(2):
            if photo is None:
                wait_for_workspace()
            gateway.workspace_retry = None
            response = call(other if peer else root, "workspace", session=other_session if peer else session,
                            workspace=request, photo=photo)["record"]
            if response["status"] != 429 or expected == 429 or attempt:
                break
            # Retry only an explicit refusal, never an ambiguous or queued write.
            assert response.get("error") == "rateLimited" and gateway.workspace_retry in range(61), (
                screen, response.get("error"), gateway.workspace_retry,
            )
            time.sleep(gateway.workspace_retry + 1)
        assert response["status"] == expected, (screen, response["status"], response.get("error"))
        return response.get("panel")

    def link(panel, screen, *, name=None):
        return next(row["id"] for row in panel["rows"]
                    if row["screen"] == screen and (name is None or row["name"] == name))

    # Follow the same links as a user. A directly callable form is not useful if its parent never links to it.
    open_panel("serverAddCare", values={"name": "Check label"})
    open_panel("serverAddTemplate", values={"name": "Template", "body": "Example", "is_archived": "false"})
    event = {field["key"]: field["value"] for field in open_panel("serverAddEvent")["fields"]}
    open_panel("serverAddEvent", values={**event, "name": "Custom event"})
    home = open_panel("serverHome")
    for destination in ("serverPlants", "serverSettings", "serverCatalogs", "serverMonitoring", "serverInbox",
                        "serverLocations", "serverStrains", "serverFiles", "serverInventory",
                        "serverDashboard", "serverJournal"):
        assert link(home, destination) == ""
    panels = {"serverHome": home}
    pending = [home]
    visited = set()
    while pending:
        for row in pending.pop()["rows"]:
            screen = row["screen"]
            if screen.startswith("serverOffline"):
                continue  # Local queue and prepared pages are verified separately.
            # Visit one branch per screen, even for reports with timestamped IDs.
            # Only rule kinds and location levels lead to different forms.
            identity = row["id"] if screen in ("serverRule", "serverRules") else ""
            if screen in ("serverChannel", "serverNewRule") and row["name"].startswith("Reference channel"):
                continue  # The second sensor is exercised through the comparison picker.
            if screen in ("serverDashboard", "serverJournal", "serverPlantActions"):
                continue  # Follow the same site and plant through the planner and actions below.
            if screen == "serverPlantList" and row["id"]:
                continue  # Filtered lists are exercised separately via both links on the plant.
            if screen in ("serverPlantDevices", "serverPlantChannels", "serverDevicePlants",
                          "serverDeviceLocations", "serverLocationDevices", "serverLocationChannels"):
                continue  # Exercise these relations after all versioned plant and location edits.
            if screen in ("serverChooseControl", "serverDiscoverRemote"):
                continue  # Exercise this link with the read-only catalog below.
            if screen == "serverLocation":
                identity = row["id"].partition(":")[0]
            destination = (screen, identity)
            if not screen or destination in visited:
                continue
            visited.add(destination)
            panel = open_panel(screen, row["id"])
            assert panel["title"] == screen
            panels[screen] = panel
            pending.append(panel)
    settings = open_panel("serverConnection", "mail")
    assert settings["webPath"] == "/settings/connections/email"
    assert all(not row["detail"] for row in settings["rows"])
    for screen in ("serverUsers", "serverProfiles", "serverLifecycle", "serverAddMeasurement", "serverAddEvent",
                   "serverChannels", "serverRules", "serverDiagnostics", "serverDeliveries",
                   "serverChooseDevicePlace", "serverAddDevice", "serverEditDevice",
                   "serverPowerSettings", "serverDisconnectControl", "serverInventory", "serverItems",
                   "serverInventoryAnalysis", "serverAddItem", "serverEditItem", "serverStockBalances",
                   "serverStockMovements", "serverStockMovement", "serverChooseStockLocation", "serverReceiveStock",
                   "serverChooseRuleChannel", "serverNewRule", "serverAddMissing", "serverAddThreshold",
                   "serverFavorites", "serverPinChannel", "serverCompareChannels",
                   "serverTrendDay", "serverTrendWeek", "serverTrendMonth",
                   "serverCompareDay", "serverCompareWeek", "serverCompareMonth",
                   "serverPreviousDay", "serverPreviousWeek", "serverPreviousMonth",
                   "serverEditMissing", "serverEditThreshold", "serverAcknowledge", "serverSchedule",
                   "serverReadings", "serverSource", "serverMarkRead", "serverSnooze", "serverPlantBatch",
                   "serverEditPlant", "serverPlantDuration", "serverMaintainPlant", "serverMovePlant", "serverChangeStrain",
                   "serverEditSite", "serverEditRoom", "serverEditZone", "serverAddZone",
                   "serverEditStrain", "serverStrainDuration", "serverArchiveStrain", "serverStrainBatch",
                   "serverPlantPhotos", "serverLocationPhotos", "serverStrainPhotos", "serverRecordImages", "serverUploadImage",
                   "serverFile", "serverEditFile", "serverFileDestinations", "serverAddFolder",
                   "serverEditTemplate", "serverEditEvent", "serverEditCare", "serverEditMeasurement"):
        assert panels[screen]["title"] == screen

    def values_of(screen):
        return {field["key"]: field["value"] for field in panels[screen]["fields"]}

    def follow(parent, screen, *, peer=False, label=None):
        target = next(row["id"] for row in parent["rows"]
                      if row["screen"] == screen and (label is None or row["label"] == label))
        panel = open_panel(screen, target, peer=peer)
        assert panel["title"] == screen
        panels[screen] = panel
        return panel

    def ids(panel, screen):
        return [row["id"] for row in panel["rows"] if row["screen"] == screen]

    def confirm(parent, screen, peer=False, *, name=None):
        identifier = link(parent, screen, name=name)
        panels[screen] = open_panel(screen, identifier, peer=peer)
        assert values_of(screen) == {"confirm": "false"}
        open_panel(screen, identifier, {"confirm": "true"}, peer=peer)

    def submit_confirmed(parent, screen, **edits):
        follow(parent, screen)
        fields = values_of(screen)
        assert fields.get("confirm") == "false"
        open_panel(screen, link(parent, screen), {**fields, **edits, "confirm": "true"}, peer=True)

    # An edit on one paired device must not be overwritten by a stale form on another.
    themes = panels["serverThemes"]
    assert themes["webPath"] == "/settings/themes"
    assert values_of("serverThemePreset")["preset"] == "botanical"
    colors = values_of("serverThemeLight")
    revision = link(themes, "serverThemeLight")
    open_panel("serverThemeLight", revision, {**colors, "accent": "#6745A8"})
    open_panel("serverThemePreset", revision, {"preset": "slate"}, expected=409, peer=True)
    updated = open_panel("serverThemes", peer=True)
    follow(updated, "serverThemeLight", peer=True)
    assert values_of("serverThemeLight") == {**colors, "accent": "#6745a8"}
    follow(updated, "serverThemePreset", peer=True)
    assert values_of("serverThemePreset") == {"preset": "custom"}

    channels = {row["name"]: row["id"] for row in panels["serverChooseRuleChannel"]["rows"]
                if row["screen"] == "serverNewRule"}
    sensor = channels["Example channel"]
    assert link(panels["serverChannel"], "serverRules") == sensor
    assert link(panels["serverMonitoring"], "serverFavorites") == ""
    assert not any(row["screen"] == "serverChannel" for row in panels["serverFavorites"]["rows"])
    assert link(panels["serverChannel"], "serverPinChannel") == sensor
    assert values_of("serverPinChannel") == {"confirm": "false"}
    open_panel("serverPinChannel", sensor, {"confirm": "true"})
    favorites = open_panel("serverFavorites", peer=True)
    assert [row["id"] for row in favorites["rows"] if row["screen"] == "serverChannel"] == [sensor]
    confirm(open_panel("serverChannel", sensor, peer=True), "serverUnpinChannel", peer=True)
    assert not any(row["screen"] == "serverChannel" for row in open_panel("serverFavorites")["rows"])
    print("Both paired clients verified shared favorites and removal.", flush=True)

    for screen, change in (("serverAddThreshold", {"minimum": "0,25"}), ("serverAddMissing", {"delay_seconds": "900"})):
        assert link(panels["serverNewRule"], screen) == sensor
        values = {**values_of(screen), **change, "name": screen, "is_enabled": "false"}
        open_panel(screen, sensor, values)
        confirmed = open_panel("serverRules", sensor, peer=True)
        assert any(row["name"] == screen and row["badge"] == "disabled" for row in confirmed["rows"])

    assert link(panels["serverChannel"], "serverCompareChannels") == sensor
    pair = link(panels["serverCompareChannels"], "serverCompareDay")
    assert pair == sensor + ":" + channels["Reference channel"]
    for period, delta, heights in (("Day", 2, [1.0]), ("Week", 4, [0.75, 1.0]), ("Month", 6, [0.5, 0.75, 1.0])):
        comparison = panels["serverCompare" + period]
        assert not comparison["canExport"] and link(comparison, "serverCompareChannels") == pair
        series = {row["name"]: [n for n in row["readingTrend"] if n is not None]
                  for row in comparison["rows"] if row.get("readingTrend")}
        assert series == {"Example channel": heights, "Reference channel": [0.0]}
        for other_period in ("Day", "Week", "Month"):
            if period != other_period:
                assert link(comparison, "serverCompare" + other_period) == pair

        trend = panels["serverTrend" + period]
        screen = "serverPrevious" + period
        assert link(trend, screen) == sensor + ":" + trend["reportAsOf"]
        previous = panels[screen]
        assert not previous["canExport"]
        details = {row["label"]: row["detail"] for row in previous["rows"]}
        assert details["serverPairedIntervals"] == "1" and details["serverMeanDelta"] == f"{delta} °C"
        plots = {row["label"]: row["readingTrend"] for row in previous["rows"] if row.get("readingTrend")}
        baseline = plots["serverPreviousPeriod"]
        assert [n for n in baseline if n is not None] == [0.0]
        assert plots["serverCurrentPeriod"][baseline.index(0.0)] == 1.0
    empty = open_panel("serverCompareChannels", pair)
    assert any(row["label"] == "serverNoMatchingChannels" for row in empty["rows"])
    print("Connected charts verified on a common scale and against all three previous periods.", flush=True)

    report = panels["serverTrendDay"]
    assert report["canExport"] and link(panels["serverChannel"], "serverTrendDay") == sensor
    series = report["rows"][0]["readingTrend"]
    assert len(series) == 25 and [n for n in series if n is not None] == [0.5]
    for fmt, signature in (("csv", b"\xef\xbb\xbfmeasurement_id,"), ("pdf", b"%PDF-")):
        export = dict(screen="serverTrendDay", id=sensor, reportAsOf=report["reportAsOf"],
                      exportFormat=fmt, reportLocale="fr")
        saved = call(root, "workspace", session=session, workspace=export)["record"]
        assert saved["status"] == 200, (fmt, saved.get("error"))
        file = saved["data"][0]["file"]
        assert file["name"].endswith("." + fmt)
        content = base64.b64decode(file["content"], validate=True)
        assert content.startswith(signature)
        if fmt == "csv":
            samples = list(csv.DictReader(io.StringIO(content.decode("utf-8-sig"), newline="")))
            assert len(samples) == 1 and samples[0]["sensor_id"] == sensor
            assert float(samples[0]["value"]) == 26 and samples[0]["unit"] == "°C"
        else:
            assert content.rstrip().endswith(b"%%EOF")
    print("Both rule types, channel chart, CSV and PDF verified against the paired server.", flush=True)

    # Following either relation must preserve its filter even if we already visited the general list.
    plant = panels["serverPlant"]
    for target in ("serverLocation", "serverStrain"):
        parent = open_panel(target, link(plant, target))
        scope = link(parent, "serverPlantList")
        assert scope and link(open_panel("serverPlantList", scope), "serverPlant")
    plant_id = link(panels["serverPlantList"], "serverPlant")

    # Read the original due date before the duration changes below.
    dashboard = follow(home, "serverDashboard")
    site = link(plant, "serverLocation")
    assert link(dashboard, "serverDashboardGroup", name="Remote") == site
    group = follow(dashboard, "serverDashboardGroup", peer=True)
    assert ids(group, "serverPlant") == [plant_id]
    assert set(ids(group, "serverChannel")) == set(channels.values())
    assert link(group, "serverPlantList") == site and link(group, "serverPlants") == site
    batch = follow(group, "serverPlants")
    for destination in ("serverPlantList", "serverChooseStrain", "serverMovePlace", "serverChooseBatchAction"):
        assert link(batch, destination) == site
    due = follow(group, "serverDashboardPlants", label="serverDashboardDue")
    assert ids(due, "serverPlant") == [plant_id]
    room = follow(group, "serverDashboardGroup", label="serverRoom")
    zone = follow(room, "serverDashboardGroup", label="serverZone", peer=True)
    assert link(zone, "serverLocation") == link(panels["serverLocation"], "serverLocationPhotos")
    week = follow(group, "serverPlanningWeek")
    assert week["webPath"] == "/culture/planning" and len(ids(week, "serverPlanningDay")) == 7
    month = follow(week, "serverPlanningMonth", peer=True)
    dates = [row for row in month["rows"] if row["screen"] == "serverPlanningDay" and row["name"]]
    assert len(dates) in range(28, 32)
    if not any(row["label"] == "serverDayProgress" for row in month["rows"]):
        # The test may cross midnight at the end of the fixture's month.
        month = follow(month, "serverPlanningMonth", label="serverPreviousPeriod")
    day = follow(month, "serverPlanningDay", label="serverDayProgress")
    assert plant_id in ids(day, "serverPlant")
    upcoming = follow(day, "serverPlanningUpcoming", peer=True)
    assert any(row["id"] == plant_id and row["warning"] for row in upcoming["rows"])
    actions = follow(plant, "serverPlantActions")
    assert link(plant, "serverPlantActions") == plant_id
    target = follow(actions, "serverRecordStage", peer=True)
    assert any(row["badge"] == "growth" and row["label"] == "plantEvent_repot_growth" for row in target["rows"])
    assert values_of("serverRecordStage") == {"comment": "", "confirm": "false", "template": "", "attachment": ""}
    # The next edit still uses the original version. Opening the form must not transition the plant.
    overview = follow(group, "serverOverviewWeek")
    assert link(overview, "serverOverviewMonth") == site
    summary = follow(overview, "serverOverviewMonth", peer=True)
    assert any(row["label"] == "serverMaintenanceCount" and row["name"] == "1" for row in summary["rows"])
    assert summary["canExport"] and summary["reportAsOf"] == "refresh"
    snapshot = dict(screen="serverOverviewMonth", id=site, reportAsOf=summary["reportAsOf"], reportLocale="fr")
    wait_for_workspace()
    report = call(root, "workspace", session=session, workspace=dict(snapshot, exportFormat="pdf"))["record"]
    assert report["status"] == 200 and report["overviewPdf"]["site"] == summary["subject"]
    assert any(line["label"] == "serverMaintenanceCount" and line["value"] == "1"
               for page in report["overviewPdf"]["pages"] for line in page)
    wait_for_workspace()
    report = call(root, "workspace", session=session, workspace=dict(snapshot, exportFormat="csv"))["record"]
    assert report["status"] == 200
    contents = base64.b64decode(report["data"][0]["file"]["content"], validate=True).decode("utf-8-sig")
    assert any(row["metric"] == "serverMaintenanceCount" and row["value"] == "1"
               for row in csv.DictReader(io.StringIO(contents, newline="")))
    print("Paired PDF and CSV use the selected site and authorized monthly totals.", flush=True)
    filters = follow(follow(group, "serverJournal"), "serverJournalFilters")
    journal = follow(filters, "serverJournal", label="serverCritical", peer=True)
    assert any(row["label"] == "serverCritical" and row["badge"] == "serverSelected" for row in journal["rows"])
    incident = follow(journal, "serverJournalEvent")
    assert any(row["label"] == "serverBody" and row["detail"] == "Inspect the door" for row in incident["rows"])
    print("Both clients navigated scoped groups, calendars, overdue tasks, activity and journal filters.", flush=True)

    editor = link(plant, "serverEditPlant")
    changes = {**values_of("serverEditPlant"), "notes": "Inspection"}
    open_panel("serverEditPlant", editor, changes)
    open_panel("serverEditPlant", editor, changes, expected=409, peer=True)
    updated = open_panel("serverPlant", plant_id)
    assert any(row["label"] == "notes" and row["detail"] == "Inspection" for row in updated["rows"])
    duration = link(open_panel("serverPlantDurations", plant_id), "serverPlantDuration")
    open_panel("serverPlantDuration", duration, {"days": "17", "reset": "false"})
    updated_duration = link(open_panel("serverPlantDurations", plant_id), "serverPlantDuration")
    fields = open_panel("serverPlantDuration", updated_duration)["fields"]
    assert next(field["value"] for field in fields if field["key"] == "days") == "17"
    open_panel("serverPlantDuration", updated_duration, {"days": "17", "reset": "true"})

    zone = link(panels["serverLocation"], "serverEditZone")
    edit = {**values_of("serverEditZone"), "description": "Revised"}
    open_panel("serverEditZone", zone, edit)
    open_panel("serverEditZone", zone, edit, expected=409, peer=True)
    new_room = link(panels["serverRooms"], "serverAddRoom")
    open_panel("serverAddRoom", new_room, {**values_of("serverAddRoom"), "name": "Room 2"})
    rooms = open_panel("serverRooms", new_room)
    assert any(row["name"] == "Room 2" and row["detail"].startswith("R-") for row in rooms["rows"])

    file_id = link(panels["serverFile"], "serverEditFile")
    open_panel("serverEditFile", file_id, {**values_of("serverEditFile"), "title": "Revised attachment"})
    assert open_panel("serverFile", link(panels["serverFiles"], "serverFile"))["subject"] == "Revised attachment"

    # A new attachment starts at the root. Create a destination, move it and restore both archives.
    document = link(panels["serverFiles"], "serverFile")
    destinations = link(panels["serverFile"], "serverFileDestinations")
    open_panel("serverAddFolder", link(panels["serverFileDestinations"], "serverAddFolder"), {"name": "Records"})
    folders = open_panel("serverFileDestinations", destinations)
    folder = link(folders, "serverFileDestinations")
    confirm(open_panel("serverFileDestinations", folder), "serverMoveFile")
    confirm(open_panel("serverFile", document), "serverArchiveFile")
    assert link(open_panel("serverArchivedFiles"), "serverFile") == document
    confirm(open_panel("serverFile", document), "serverRestoreFile")
    assert link(open_panel("serverFiles"), "serverFile") == document
    strain = next(row["id"] for row in panels["serverStrains"]["rows"] if row["name"] == "Alternative")
    strain_editor = link(open_panel("serverStrain", strain), "serverEditStrain")
    fields = open_panel("serverEditStrain", strain_editor)["fields"]
    values = {field["key"]: field["value"] for field in fields}
    open_panel("serverEditStrain", strain_editor, {**values, "classification": "hybrid", "is_triploid": "true"})
    record = open_panel("serverStrain", strain)
    assert any(row["badge"] == "trait_hybrid" for row in record["rows"])
    confirm(record, "serverArchiveStrain")
    confirm(open_panel("serverStrain", strain), "serverRestoreStrain")
    assert link(open_panel("serverStrain", strain), "serverArchiveStrain")
    # The archive round trip advanced one version. Both clients must now use a fresh selection.
    batch = open_panel("serverStrainBatch", link(panels["serverStrains"], "serverStrainBatch"))
    chosen = {f["key"]: f["subject"] for f in batch["fields"] if f["kind"] == "toggle"}
    assert sorted(chosen.values()) == ["Alternative", "Sample"]
    assert all(f["value"] == ("false" if f["key"] in chosen else "") for f in batch["fields"])
    changes = {f["key"]: "true" if f["key"] in chosen else "" for f in batch["fields"]}
    changes.update(is_f1="false", seed_type="regular", classification="clear", aroma="Fresh")
    open_panel("serverStrainBatch", values=changes)
    open_panel("serverStrainBatch", values={**changes, "aroma": "Stale"}, expected=409, peer=True)
    for row in panels["serverStrains"]["rows"]:
        if row["screen"] != "serverStrain":
            continue
        target = link(open_panel("serverStrain", row["id"], peer=True), "serverEditStrain")
        fields = open_panel("serverEditStrain", target, peer=True)["fields"]
        saved = {field["key"]: field["value"] for field in fields}
        assert saved["is_f1"] == "false" and saved["classification"] == ""
        assert saved["seed_type"] == "regular" and saved["aroma"] == "Fresh"
        assert saved["is_triploid"] == ("true" if row["id"] == strain else "false")
    # Link existing records without copying a file or consuming an inventory item.
    current = open_panel("serverStrain", strain)
    stocks = open_panel("serverSeedStocks", link(current, "serverSeedStocks"))
    assert [row["screen"] for row in stocks["rows"]] == ["serverOfflinePrepare", "serverLinkSeedStock"]
    confirm(stocks, "serverLinkSeedStock")
    linked = open_panel("serverStrain", strain, peer=True)
    assert any(row["label"] == "stockForStrain" and row["detail"] == "0" for row in linked["rows"])
    confirm(linked, "serverUnlinkSeedStock")
    current = open_panel("serverStrain", strain)
    assert not any(row["label"] == "stockForStrain" for row in current["rows"])
    gallery = open_panel("serverStrainPhotos", link(current, "serverStrainPhotos"))
    picker = open_panel("serverStrainImages", link(gallery, "serverStrainImages"))
    image = next(row for row in picker["rows"] if row["screen"] == "serverLinkStrainImage")
    preview = base64.b64decode(image["thumbnail"], validate=True)
    assert preview.startswith(b"\xff\xd8") and len(preview) <= 24576
    confirm(picker, "serverLinkStrainImage")
    refreshed = open_panel("serverStrainPhotos", strain, peer=True)
    assert link(refreshed, "serverFile") == document
    empty = open_panel("serverStrainImages", link(refreshed, "serverStrainImages"))
    assert [row["screen"] for row in empty["rows"]] == ["serverUploadImage"]
    open_panel("serverLinkStrainImage", link(picker, "serverLinkStrainImage"), {"confirm": "true"}, 409, peer=True)
    upload = link(empty, "serverUploadImage")
    assert upload == link(refreshed, "serverUploadImage") != link(picker, "serverUploadImage")
    editor = open_panel("serverUploadImage", upload)
    field, = editor["fields"]
    assert field["kind"] == "photo" and field["required"] and editor["action"] == "serverUploadPhoto"
    # Small, valid PNG separate from the existing library attachment.
    photo = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAUAAAAFCAIAAAACDbGyAAAACXBIWXMAAA7EAAAOxAGVKw4b"
                             "AAAAFElEQVQImWOcsT2KAQkwMaACUvkAg5wBs7G+agkAAAAASUVORK5CYII=")
    values = {field["key"]: field["value"]}
    open_panel("serverUploadImage", upload, values, photo=photo)
    open_panel("serverUploadImage", upload, values, 409, peer=True, photo=photo)
    updated = open_panel("serverStrainPhotos", strain, peer=True)
    thumbnails = {row["id"]: row["thumbnail"] for row in updated["rows"] if row["screen"] == "serverFile"}
    assert len(thumbnails) == len(set(thumbnails.values())) == 2 and thumbnails[document] == image["thumbnail"]
    assert all(base64.b64decode(value, validate=True).startswith(b"\xff\xd8") for value in thumbnails.values())
    # The same image can be inherited, while history attachments remain visible only once.
    sample = link(plant, "serverStrain")
    sample_images = open_panel("serverStrainImages", sample)
    confirm(sample_images, "serverLinkStrainImage")
    plant_gallery = open_panel("serverPlantPhotos", link(plant, "serverPlantPhotos"), peer=True)
    visible = [row["id"] for row in plant_gallery["rows"] if row["screen"] == "serverFile"]
    assert len(visible) == 2 and set(visible) == set(thumbnails)
    plant_picker = open_panel("serverRecordImages", link(plant_gallery, "serverRecordImages"))
    assert [row["screen"] for row in plant_picker["rows"]] == ["serverUploadImage"]

    location = link(panels["serverLocation"], "serverLocationPhotos")
    zone_gallery = open_panel("serverLocationPhotos", location)
    zone_picker = open_panel("serverRecordImages", link(zone_gallery, "serverRecordImages"))
    confirm(zone_picker, "serverLinkRecordImage")
    open_panel("serverUploadImage", link(zone_gallery, "serverUploadImage"), values, 409, photo=photo)
    updated_zone = open_panel("serverLocationPhotos", location, peer=True)
    assert link(updated_zone, "serverFile") in thumbnails
    open_panel("serverUploadImage", link(updated_zone, "serverUploadImage"), values, photo=photo)
    choices = follow(open_panel("serverLocationPhotos", location), "serverChooseCover")
    chosen = link(choices, "serverSetCover").split(":")[-2]
    confirm(choices, "serverSetCover", peer=True)
    refreshed = open_panel("serverLocationPhotos", location)
    assert [row["id"] for row in refreshed["rows"] if row["badge"] == "serverCurrentCover"] == [chosen]
    plant_picker = open_panel("serverRecordImages", link(plant_gallery, "serverRecordImages"))
    confirm(plant_picker, "serverLinkRecordImage")
    current = open_panel("serverPlantPhotos", plant_id, peer=True)
    files = [row for row in current["rows"] if row["screen"] == "serverFile"]
    assert len(files) == 3 and files[0]["id"] not in thumbnails
    print("Two clients verified stock links, uploads, previews, inheritance and stale gallery edits.", flush=True)

    # Assign the only device, then follow the reverse link on the other client.
    plant = open_panel("serverPlant", plant_id)
    devices = follow(plant, "serverPlantDevices")
    confirm(follow(devices, "serverChoosePlantDevice"), "serverAttachPlantDevice")
    devices = follow(plant, "serverPlantDevices", peer=True)
    device_id = link(panels["serverHardware"], "serverDevice")
    assert ids(devices, "serverDevice") == [device_id]
    device = follow(devices, "serverDevice", peer=True)
    plants = follow(device, "serverDevicePlants", peer=True)
    assert ids(plants, "serverPlant") == [plant_id]
    plant = follow(plants, "serverPlant")

    def check_channel_display(parent, scope, field, empty_label):
        listing = f"server{scope}Channels"
        editor = f"serverEdit{scope}Channel"
        hide, reset = f"serverHide{scope}Channels", f"serverReset{scope}Channels"
        overview = follow(parent, listing)
        default_order = ids(overview, "serverChannel")
        assert sorted(default_order) == sorted(channels.values())
        assert not ids(overview, reset)
        names = {row["id"]: row["name"] for row in overview["rows"] if row["screen"] == "serverChannel"}
        assert names == {identifier: name + " · Sample device" for name, identifier in channels.items()}
        choices = follow(overview, f"serverChoose{scope}Channel")
        selection = link(choices, editor, name=names[default_order[-1]])
        panels[editor] = open_panel(editor, selection)
        assert values_of(editor) == {"visible": "true", "position": "2"}
        labels = {item["key"]: item["label"] for item in panels[editor]["fields"]}
        assert labels == {"visible": field + "Visible", "position": field + "Position"}
        open_panel(editor, selection, {"visible": "true", "position": "1"})

        # Each client verifies the other client's change before submitting the next one.
        reordered = follow(parent, listing, peer=True)
        assert ids(reordered, "serverChannel") == default_order[::-1]
        choices = follow(reordered, f"serverChoose{scope}Channel", peer=True)
        selection = link(choices, editor, name=names[default_order[0]])
        open_panel(editor, selection, {"visible": "false", "position": "2"}, peer=True)
        single = follow(parent, listing)
        assert ids(single, "serverChannel") == [default_order[-1]]
        confirm(single, hide)
        hidden = follow(parent, listing, peer=True)
        assert not ids(hidden, "serverChannel") and not ids(hidden, hide)
        assert any(row["label"] == empty_label for row in hidden["rows"])
        confirm(hidden, reset, peer=True)
        restored = follow(parent, listing)
        assert ids(restored, "serverChannel") == default_order and not ids(restored, reset)
        for action in (hide, reset):
            assert panels[action]["action"] == action and panels[action]["fields"][0]["label"] == "serverConfirm"

    check_channel_display(plant, "Plant", "serverChannel", "serverNoVisibleChannels")
    confirm(follow(plant, "serverPlantDevices"), "serverDetachPlantDevice")
    assert not ids(follow(device, "serverDevicePlants", peer=True), "serverPlant")

    # Only detach the new zone. Re-read the assignment IDs after each mutation.
    places = follow(device, "serverDeviceLocations")
    site = link(plant, "serverLocation")
    assert ids(places, "serverLocation") == [site]
    choices = follow(places, "serverChooseDeviceLocation")
    zone_name, = [row["name"] for row in choices["rows"] if row["label"] == "serverZone"]
    confirm(choices, "serverAttachLocation", name=zone_name)
    places = follow(device, "serverDeviceLocations", peer=True)
    assert set(ids(places, "serverLocation")) == {site, location}
    assert link(places, "serverLocation", name=zone_name) == location
    zone = open_panel("serverLocation", location, peer=True)
    assert ids(follow(zone, "serverLocationDevices", peer=True), "serverDevice") == [device_id]
    confirm(places, "serverDetachLocation", peer=True, name=zone_name)
    assert not ids(follow(zone, "serverLocationDevices"), "serverDevice")
    places = follow(device, "serverDeviceLocations")
    assert ids(places, "serverLocation") == [site]
    site_record = follow(places, "serverLocation")
    assert link(site_record, "serverLocationChannels") == site
    check_channel_display(site_record, "Location", "serverTile", "serverNoVisibleTiles")
    print("Two clients verified assignments, plant channels and shared dashboard tile preferences.", flush=True)
    # Preserve the three stock movements from the offline replay and the hardware's power schedule.
    items = panels["serverItems"]
    assert ids(panels["serverInventoryAnalysis"], "serverItem") == [link(items, "serverItem", name="Sample")]
    assert len(ids(panels["serverStockMovements"], "serverStockMovement")) == 3
    assert any(row["name"] == "Shelf" and row["detail"] == "105.000 g"
               for row in panels["serverStockBalances"]["rows"])
    sample_id = link(items, "serverItem", name="Sample")
    for movement, quantity in (("serverIssueStock", "1"), ("serverTransferStock", "2")):
        current = open_panel("serverItem", sample_id)
        places = follow(current, "serverChooseStockLocation", label=movement)
        if movement == "serverTransferStock":
            places = follow(places, "serverChooseStockLocation")
        follow(places, movement)
        change = {"quantity": quantity, "reason": "Replayed movement"}
        for peer in (False, True):
            open_panel(movement, link(places, movement), change, peer=peer)
    balances = follow(open_panel("serverItem", sample_id), "serverStockBalances", peer=True)
    assert {row["name"]: row["detail"] for row in balances["rows"] if row["name"]} == {
        "Shelf": "102.000 g", "Warehouse": "2.000 g",
    }
    packet_id = link(items, "serverItem", name="Seed packet")
    packet = open_panel("serverItem", packet_id)
    update = link(packet, "serverEditItem")
    follow(packet, "serverEditItem")
    changes = {**values_of("serverEditItem"), "threshold": "1"}
    open_panel("serverEditItem", update, changes)
    open_panel("serverEditItem", update, changes, expected=409, peer=True)
    low_stock = follow(panels["serverInventory"], "serverLowStock", peer=True)
    assert ids(low_stock, "serverItem") == [packet_id]
    assert any(row["warning"] and row["label"] == "serverStockThreshold"
               for row in follow(low_stock, "serverItem", peer=True)["rows"])

    device = open_panel("serverDevice", device_id, peer=True)
    edit = link(device, "serverEditDevice")
    follow(device, "serverEditDevice", peer=True)
    changes = {**values_of("serverEditDevice"), "manufacturer": "Example", "confirm": "true"}
    open_panel("serverEditDevice", edit, changes, peer=True)
    open_panel("serverEditDevice", edit, changes, expected=409)
    device = open_panel("serverDevice", device_id)
    follow(device, "serverEditDevice")
    assert values_of("serverEditDevice") == {**changes, "confirm": "false"}
    follow(device, "serverPowerSettings")
    assert values_of("serverPowerSettings") == {
        "mode": "auto", "on_at": "12:00", "off_at": "18:00", "timezone": "UTC", "confirm": "false",
    }
    print("Both clients verified stock and device edits, stale revisions and an unchanged schedule.", flush=True)
    submit_confirmed(panels["serverHardware"], "serverAddDevice", name="Sample pump", category="pump")
    pump_id = link(open_panel("serverHardware", peer=True), "serverDevice", name="Sample pump")
    pump = open_panel("serverDevice", pump_id)
    # An unavailable catalog must remain retryable without changing the device.
    open_panel("serverDiscoverRemote", "home_assistant", expected=503)
    open_panel("serverChooseControl", link(pump, "serverChooseControl"), expected=503)
    with HTTPServer(("127.0.0.1", 18123), ControlCatalog) as catalog:
        catalog.command_attempted = False
        worker = Thread(target=catalog.serve_forever, daemon=True)
        worker.start()
        try:
            discovered = open_panel("serverDiscoverRemote", "home_assistant")
            assert link(discovered, "serverImportRemote", name="Test switch")
            targets = follow(pump, "serverChooseControl")
            assert [row["name"] for row in targets["rows"]] == ["Test switch"]
            submit_confirmed(targets, "serverPumpSettings", mode="timer", seconds="60")
        finally:
            catalog.shutdown()
            worker.join()
        assert not catalog.command_attempted
    follow(open_panel("serverDevice", pump_id), "serverPumpSettings", peer=True)
    assert values_of("serverPumpSettings") == {"mode": "timer", "seconds": "60", "confirm": "false"}
    print("Both clients verified stock issues, transfers and simulated control setup without operating a device.", flush=True)
    # Use the same plant through both clients. Never start a device or change inventory here.
    def current_plant():
        return open_panel("serverPlant", plant_id, peer=True)

    actions = follow(current_plant(), "serverPlantActions")
    follow(actions, "serverFertilizePlant")
    submit_confirmed(actions, "serverWaterPlant", water_liters="0.5", comment="Verified on both clients")
    history = follow(current_plant(), "serverPlantHistory")
    assert len(ids(history, "serverPlantHistory")) <= 10
    entry = follow(history, "serverPlantHistory", label="serverWaterPlain", peer=True)
    assert any("Verified on both clients" in row["detail"] for row in entry["rows"])
    event_id = link(entry, "serverCorrectEvent").rsplit(":", 1)[0]
    submit_confirmed(entry, "serverCorrectEvent", reason="Correct note", comment="Revised note")
    corrected = open_panel("serverPlantHistory", event_id)
    assert any("Revised note" in row["detail"] for row in corrected["rows"])
    library = follow(corrected, "serverEventFiles", peer=True)
    attached = link(library, "serverAttachEventFile").split(":")[-2]
    confirm(library, "serverAttachEventFile")
    assert attached in ids(open_panel("serverPlantHistory", event_id, peer=True), "serverFile")
    open_panel("serverAttachEventFile", link(library, "serverAttachEventFile"), {"confirm": "true"}, 409, peer=True)

    # Use the cycle configured in the fixture. The second submission must be a no-op.
    actions = follow(current_plant(), "serverPlantActions")
    submit_confirmed(actions, "serverRecordStage")
    # Replay from the submitting client. The other client has a prepared form and would timestamp a new edit.
    open_panel("serverRecordStage", link(actions, "serverRecordStage"),
               {**values_of("serverRecordStage"), "confirm": "true"}, peer=True)
    submit_confirmed(current_plant(), "serverMarkMother")
    submit_confirmed(current_plant(), "serverTakeCuttings", prefix="Sample cutting")
    cuttings = follow(current_plant(), "serverCuttings", peer=True)
    assert len(ids(cuttings, "serverPlant")) == 1
    child = follow(cuttings, "serverPlant")
    assert link(child, "serverPlant") == plant_id
    submit_confirmed(child, "serverDeletePlant")
    assert not ids(current_plant(), "serverCuttings")
    submit_confirmed(current_plant(), "serverEndMother")

    # Flowering, harvest, racks and jars. A weight is required before maturation.
    for expected in ("flowering", "hanging_drying", "rack_drying", "curing"):
        actions = follow(current_plant(), "serverPlantActions")
        assert any(row["badge"] == expected for row in actions["rows"])
        submit_confirmed(actions, "serverRecordStage")
    submit_confirmed(follow(current_plant(), "serverPlantActions"), "serverWeighPlant", harvest_weight_grams="10.25")
    assert any(row["badge"] == "maturation" for row in current_plant()["rows"])
    print("Both clients verified plant history, growth, cuttings, deletion, harvest weight and maturation.", flush=True)
    account = open_panel("serverAccount")
    follow(account, "serverEditAccount")
    profile = {"name": "Local test account"}
    open_panel("serverEditAccount", link(account, "serverEditAccount"), profile)
    open_panel("serverEditAccount", link(account, "serverEditAccount"), profile, 409, peer=True)
    account = open_panel("serverAccount", peer=True)
    follow(account, "serverEditAccount", peer=True)
    assert values_of("serverEditAccount") == profile
    options = {"status": "planned", "channels": "false"}
    follow(account, "serverDisplayPreferences")
    display_id = link(account, "serverDisplayPreferences")
    open_panel("serverDisplayPreferences", display_id, options, peer=True)
    open_panel("serverDisplayPreferences", display_id, options, 409)
    follow(open_panel("serverAccount"), "serverDisplayPreferences")
    assert values_of("serverDisplayPreferences") == options
    print("Both clients verified the cover, history correction, attachment, account and dashboard preferences.", flush=True)
    print(f"Native workspace reached {len(panels)} distinct panels from the paired home.", flush=True)
    care = panels["serverCareBatch"]
    assert any(field["kind"] == "toggle" and field["subject"] and field["value"] == "false" for field in care["fields"])
    assert link(panels["serverCareTypes"], "serverCleanCare") == ""
    current = panels["serverCleanCare"]
    removal = next(row["id"] for row in current["rows"] if row["name"] == "Check label")
    confirm = open_panel("serverRemoveCare", removal)
    assert confirm["fields"][0]["value"] == "false"
    open_panel("serverRemoveCare", removal, {"confirm": "true"})
    assert all(row["id"] != removal for row in open_panel("serverCleanCare")["rows"])
    identifier = link(panels["serverAccount"], "serverPreferences")
    form = panels["serverPreferences"]
    values = {field["key"]: field["value"] for field in form["fields"]}
    values["locale"] = "fr" if values["locale"] == "en" else "en"
    assert open_panel("serverPreferences", identifier, values) is None
    open_panel("serverPreferences", identifier, values, expected=409, peer=True)
    latest = link(open_panel("serverAccount", peer=True), "serverPreferences")
    assert latest != identifier
    print("Server panels, batch choices, redaction and stale preference rejection verified.", flush=True)


def exercise(root, gateway):
    credentials = json.loads(subprocess.check_output(["php", "/tmp/fixture.php", "seed", "photo"]))
    first, second = root / "first", root / "second"
    first.mkdir(mode=0o700)
    second.mkdir(mode=0o700)
    call(first, "createSite", local=True, name="Standalone")
    original = call(first, "listSites", local=True)["data"]
    assert [row["name"] for row in original] == ["Standalone"]

    account = web_account(gateway, credentials)
    code = account("POST", "account/mobile-devices/native-pairing", {})["code"]

    def connect(directory, label, **options):
        session = call(directory, "connect", label=label, **options)["session"]

        def refresh(*, media=None, photo=None, **stock):
            state = call(directory, "refresh", session=session, stock=stock or None, media=media, photo=photo)["state"]
            assert not state["error"], state["error"]
            return state

        return session, refresh

    link = gateway.origin + "/#native-pairing=" + code
    session, refresh = connect(first, "First", link=link)
    call(second, "connect", label="Second", link=link, expected_error="loginFailed")
    other, concurrent = connect(second, "Second", address=gateway.origin, **credentials)
    view = refresh(kind="load")
    assert view["sites"] == ["Remote"]
    assert view["workspaceEnabled"]
    balance, = view["stock"]["balances"]
    assert concurrent(kind="load")["stock"]["balances"] == [balance]
    target = {"id": balance["id"], "version": balance["version"]}
    print("HTTPS pairing, single-use link, direct login and standalone profile verified.", flush=True)

    gateway.offline = True
    queued = refresh(kind="issue", quantity="2.5", **target)
    assert queued["accepted"] and queued["pending"] == 1 and queued["journal"]["offline"]
    gateway.offline = False
    assert concurrent(kind="receipt", quantity="7.5", **target)["pending"] == 0
    conflict, = refresh()["stock"]["drafts"]
    assert conflict["paused"] and conflict["error"] == "stockChanged"
    assert conflict["quantity"] == "2.5" and conflict["previous"] == "100"
    assert conflict["version"] != balance["version"]
    retry = {key: conflict[key] for key in ("id", "attempts", "version")}
    stale = refresh(kind="retry", **(retry | {"version": balance["version"]}))
    assert stale["issue"] == "stockChanged" and stale["pending"] == 1
    assert len(gateway.writes) == 2 and gateway.writes[-1] == (conflict["id"], 409)
    print("Offline change paused on conflict. Stale confirmation rejected.", flush=True)

    # Lose the successful response. Only the original request may be replayed.
    gateway.lose_receipt = True
    interrupted = refresh(kind="retry", **retry)
    assert not gateway.lose_receipt and interrupted["pending"] == 1
    photo = Path("/tmp/attachment.png").read_bytes()
    interrupt_upload(gateway, concurrent, photo)
    print("Stock and photo responses dropped. Waiting for both clients to retry.", flush=True)
    deadline = time.monotonic() + 50
    while time.monotonic() < deadline:
        time.sleep(4)
        if refresh()["pending"] == 0 and concurrent()["pending"] == 0:
            break
    else:
        raise AssertionError("The outbox did not drain after reconnecting")
    assert len(gateway.writes) == 4
    for request_id, status in gateway.writes[-2:]:
        assert request_id == conflict["id"] and 200 <= status < 300
    balances = refresh()["stock"]["balances"]
    assert balances == concurrent()["stock"]["balances"]
    document = resume_download(gateway, first, session, refresh, photo)
    subprocess.run(["php", "/tmp/fixture.php", "seed-stock"], check=True)
    offline_reminder(first, session, second, other, gateway)
    connected_workspace(first, session, second, other, gateway)
    call(second, "disconnect", session=other)

    # Remote revocation must hide the cache without silently discarding an unsent change.
    gateway.offline = True
    balance, = balances
    pending = refresh(kind="issue", id=balance["id"], version=balance["version"], quantity="1")
    assert pending["accepted"] and pending["pending"] == 1
    gateway.offline = False
    account("DELETE", "account/mobile-devices/" + json.loads(session)["deviceId"])
    revoked = call(first, "refresh", session=session)["state"]
    assert revoked["error"] == "sessionExpired" and revoked["pending"] == 1
    assert not revoked["sites"] and not revoked["stock"] and not revoked["journal"] and not revoked["media"]
    gateway.offline = True
    reopened = call(first, "refresh", session=session, media={"kind": "export", "id": document})["state"]
    assert reopened["error"] and not reopened["media"] and reopened["pending"] == 1
    call(first, "disconnect", session=session, localOnly=True, expected_error="deviceConflict")
    call(first, "disconnect", session=session, localOnly=True, confirmPending=True)
    subprocess.run(["php", "/tmp/fixture.php", "check", "photo"], check=True)
    assert call(first, "listSites", local=True)["data"] == original
    print("One linked attachment, no duplicate movements, revoked cache inaccessible, standalone profile intact.")


if __name__ == "__main__":
    with gateway("/tmp/loopback.pem", "/tmp/loopback.key") as server, TemporaryDirectory() as work:
        exercise(Path(work), server)

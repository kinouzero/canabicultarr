"""Standalone profile backups. Only the worker touches the database or archive."""

import tempfile
import threading
from pathlib import Path

from gi.repository import Gio, GLib, Gtk

from account import Keyring
from display_locale import display_date


class BackupVault(Keyring):
    attrs = {"slot": "automatic-backup"}


def scheduled_backup(engine, action, password, cancelled):
    def run(operation, secret=""):
        return engine.backup(engine.directory, operation, secret, cancelled)

    current = run("scheduleStatus")
    if current["error"] or action == "scheduleStatus":
        return current
    state = current["data"][0]
    vault = BackupVault()
    try:
        if action == "scheduleTick":
            if not state["due"]:
                return current
            key = vault.load()
            if key is None:
                return {"error": "backupScheduleVault"}
            return run(action, key)
        if action == "scheduleOff":
            if vault.load() is not None:
                vault.remove()
            return run(action)
        if state["days"] != 0:
            return {"error": "busy"}
        if not password.strip() or not 12 <= len(password.encode("utf-16-le")) // 2 <= 256:
            return {"error": "transferPasswordLength"}
        vault.load()  # Ensure Secret Service is accessible before writing.
        vault.save(password)
        result = run(action, password)
        if result["error"]:
            vault.remove()
        return result
    except (OSError, ValueError, GLib.Error):
        return {"error": "backupScheduleVault"}


class BackupWindow(Gtk.Window):
    def __init__(self, parent):
        self.labels = parent.labels
        super().__init__(transient_for=parent, modal=True, title=self.labels["backupTitle"],
                         default_width=480, default_height=570)
        self.owner = parent
        self.cancelled = threading.Event()
        self.pending = False
        self.connect("close-request", lambda *_: self.pending)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12,
                      margin_top=20, margin_bottom=20, margin_start=20, margin_end=20)
        self.set_child(Gtk.ScrolledWindow(child=box, hscrollbar_policy=Gtk.PolicyType.NEVER))
        box.append(Gtk.Label(label=self.labels["backupInfo"], wrap=True, xalign=0))
        self.password = Gtk.PasswordEntry(placeholder_text=self.labels["backupPassword"])
        box.append(self.password)
        for key in ("backupHint", "backupWarning"):
            box.append(Gtk.Label(label=self.labels[key], wrap=True, xalign=0))
        self.actions = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        box.append(self.actions)
        self.schedule = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        for operation, key in (("export", "backupExport"), ("previous", "backupPrevious"),
                               ("verify", "backupVerify"), ("restore", "backupRestore")):
            if operation == "previous" and not (self.owner.engine.directory / "before-transfer.cana").is_file():
                continue
            if operation == "verify":
                self.actions.append(Gtk.Label(label=self.labels["serverBackupSchedule"], xalign=0, css_classes=["heading"]))
                self.actions.append(Gtk.Label(label=self.labels["backupScheduleHelp"], wrap=True, xalign=0))
                self.actions.append(self.schedule)
                self.actions.append(Gtk.Label(label=self.labels["backupVerifyHint"], wrap=True, xalign=0))
            button = Gtk.Button(label=self.labels[key])
            button.connect("clicked", self.choose, operation)
            self.actions.append(button)
        self.message = Gtk.Label(wrap=True, xalign=0, selectable=True)
        box.append(self.message)
        self.stats = Gtk.Box(spacing=8, homogeneous=True, visible=False)
        box.append(self.stats)
        self.close_action = Gtk.Button(label=self.labels["close"])
        self.close_action.connect("clicked", lambda *_: self.cancelled.set() if self.pending else self.close())
        box.append(self.close_action)
        self.configure("scheduleStatus")

    def configure(self, operation):
        if self.pending:
            return
        self.cancelled.clear()
        self.pending = True
        self.actions.set_sensitive(False)
        self.stats.set_visible(False)
        self.message.set_text(self.labels["busy"])
        job = self.owner.worker.submit(scheduled_backup, self.owner.engine, operation, self.password.get_text(), self.cancelled)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, operation, priority=GLib.PRIORITY_DEFAULT))

    def show_schedule(self, state):
        while child := self.schedule.get_first_child():
            self.schedule.remove(child)

        def option(key, operation):
            button = Gtk.Button(label=self.labels[key])
            button.connect("clicked", lambda *_: self.configure(operation))
            self.schedule.append(button)

        if not state["days"]:
            option("serverBackupDaily", "scheduleDaily")
            option("serverBackupWeekly", "scheduleWeekly")
        else:
            title = "serverBackupDaily" if state["days"] == 1 else "serverBackupWeekly"
            self.schedule.append(Gtk.Label(label=self.labels[title], xalign=0))
            if state["due"]:
                self.schedule.append(Gtk.Label(label=self.labels["backupScheduleDue"], xalign=0, wrap=True))
                option("backupScheduleRetry", "scheduleTick")
            option("backupScheduleStop", "scheduleOff")
        for date in state["archives"]:
            when = display_date(GLib.DateTime.new_from_unix_local(date // 1000), "%x %H:%M")
            button = Gtk.Button(label=self.labels["backupScheduleCopy"] + " · " + when)
            button.connect("clicked", self.choose, f"scheduleCopy:{date}")
            self.schedule.append(button)

    def choose(self, button, operation):
        reading = operation in ("restore", "verify")
        mode = Gtk.FileChooserAction.OPEN if reading else Gtk.FileChooserAction.SAVE
        title = button.get_label()
        chooser = Gtk.FileChooserNative.new(title, self, mode, title, self.labels["cancel"])
        if reading:
            archives = Gtk.FileFilter()
            archives.add_suffix("cana")
            chooser.add_filter(archives)
        else:
            chooser.set_current_name("Canabicultarr.cana")

        def selected(dialog, response):
            file = dialog.get_file()
            dialog.destroy()
            if response == Gtk.ResponseType.ACCEPT and file:
                self.start(file, operation)

        chooser.connect("response", selected)
        chooser.show()

    def start(self, file, operation):
        if self.pending:
            return
        self.cancelled.clear()
        self.set_busy(True)
        self.stats.set_visible(False)
        self.message.set_text(self.labels["busy"])
        job = self.owner.worker.submit(self.transfer, file, operation, self.password.get_text())
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, operation))

    def transfer(self, file, operation, password):
        if operation in ("restore", "verify"):
            source = file.get_path()
            if not source:
                return {"error": "storageUnavailable"}
            return self.owner.engine.backup(source, operation, password, self.cancelled)
        with tempfile.TemporaryDirectory() as folder:
            archive = Path(folder) / "backup.cana"
            result = self.owner.engine.backup(archive, operation, password, self.cancelled)
            if result["error"]:
                return result
            if self.cancelled.is_set():
                return {"error": "cancelled"}
            try:
                Gio.File.new_for_path(str(archive)).copy(file, Gio.FileCopyFlags.NONE, None, None)
            except GLib.Error as exc:
                if exc.matches(Gio.io_error_quark(), Gio.IOErrorEnum.EXISTS):
                    return {"error": "backupFileExists"}
                raise
        return result

    def set_busy(self, busy):
        self.pending = busy
        self.close_action.set_label(self.labels["cancel" if busy else "close"])
        if busy:
            self.close_action.grab_focus()
        self.actions.set_sensitive(not busy)
        self.password.set_sensitive(not busy)

    def finish(self, future, operation):
        self.set_busy(False)
        try:
            result = future.result()
        except (OSError, ValueError, GLib.Error):
            result = {"error": "storageUnavailable"}
        message = result["error"]
        if not message:
            if operation != "scheduleStatus":
                self.password.set_text("")
            message = "backupSaved"
            if operation.startswith("schedule"):
                self.show_schedule(result["data"][0])
                if operation == "scheduleStatus":
                    self.message.set_text("")
                    return GLib.SOURCE_REMOVE
                if operation == "scheduleOff":
                    message = "backupScheduleStopped"
                if operation in ("scheduleDaily", "scheduleWeekly"):
                    message = "backupScheduleEnabled"
            elif operation == "restore":
                self.owner.remember_server(False)
                self.owner.alerts.refresh()
                message = "backupRestored"
            elif operation == "verify":
                message = "backupVerified"
                self.show_stats(result["data"][0])
        self.message.set_text(self.labels[message])
        return GLib.SOURCE_REMOVE

    def show_stats(self, totals):
        while child := self.stats.get_first_child():
            self.stats.remove(child)
        for key in ("sites", "plants", "documents"):
            tile = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
            tile.add_css_class("card")
            count = Gtk.Label(label=str(totals[key]))
            count.add_css_class("title-3")
            tile.append(count)
            tile.append(Gtk.Label(label=self.labels["backupStats" + key.title()], wrap=True))
            self.stats.append(tile)
        self.stats.set_visible(True)

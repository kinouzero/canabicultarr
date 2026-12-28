"""Network, paired devices and local site journal."""

import subprocess
from pathlib import Path
from threading import Event
from datetime import datetime
from uuid import uuid4

from gi.repository import Gdk, Gio, GLib, Gtk

from connection import column, text, timestamp
from display_locale import display_date
from sharing import addresses


def device_name(device):
    return f'#{device["id"][:8]} · {device["label"]}'


def qr_texture(link):
    import zxingcpp
    from PIL import Image

    bitmap = memoryview(zxingcpp.write_barcode(zxingcpp.BarcodeFormat.QRCode, link, 256, 256, 4))
    height, width = bitmap.shape
    image = Image.frombytes("L", (width, height), bitmap.tobytes()).convert("RGB")
    return Gdk.MemoryTexture.new(width, height, Gdk.MemoryFormat.R8G8B8,
                                 GLib.Bytes.new(image.tobytes()), width * 3)


class SharingWindow(Gtk.Window):
    def __init__(self, parent, site):
        super().__init__(transient_for=parent, modal=True, destroy_with_parent=True,
                         default_width=460, default_height=536, title=site[0])
        self.labels = parent.labels
        self.host = parent.sharing
        self.worker = parent.worker
        self.site = site
        self.pending = False
        self.invitation = 0
        self.port = Gtk.SpinButton.new_with_range(1024, 65535, 1)
        self.port.set_value(8420)
        self.address = Gtk.DropDown()
        self.title = Gtk.Entry(max_length=320, placeholder_text=self.labels["noteTitle"])
        self.body = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, height_request=90)
        self.operation = str(uuid4())

        self.stack = Gtk.Stack(vhomogeneous=False)
        self.pages = [column() for _ in range(3)]
        for page, key in zip(self.pages, ("sharingNetwork", "sharingDevices", "journal")):
            self.stack.add_titled(page, key, self.labels[key])
        self.message = text()
        self.tabs = Gtk.StackSwitcher(stack=self.stack, halign=Gtk.Align.CENTER)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12,
                      margin_top=18, margin_bottom=18, margin_start=18, margin_end=18)
        self.set_child(box)
        box.append(self.tabs)
        box.append(self.message)
        self.scroll = Gtk.ScrolledWindow(child=self.stack, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        box.append(self.scroll)
        self.stack.connect("notify::visible-child", lambda *_: self.run())
        self.connect("close-request", self.close_panel)
        self.run()

    @property
    def panel(self):
        return self.stack.get_visible_child()

    def button(self, key, callback):
        button = Gtk.Button(label=self.labels[key])
        button.connect("clicked", lambda _: callback())
        self.panel.append(button)
        return button

    def field(self, key, widget):
        label = text(self.labels[key])
        label.set_mnemonic_widget(widget)
        self.panel.append(label)
        self.panel.append(widget)

    def close_panel(self, *_):
        if self.pending:
            return True
        if self.invitation:
            GLib.source_remove(self.invitation)
            self.invitation = 0
            self.worker.submit(self.host.manage, self.site[1], "cancel")
        self.get_transient_for().sharing_window = None
        return False

    def run(self, action="view", **values):
        if self.pending:
            return
        if self.invitation:
            GLib.source_remove(self.invitation)
            self.invitation = 0
            action = "cancel"
        if action == "cancel":
            # Never keep a QR on screen while the engine is canceling or after a failure.
            while child := self.pages[0].get_first_child():
                self.pages[0].remove(child)
        network = self.panel == self.pages[0]
        self.pending = True
        self.set_focus(None)
        self.tabs.set_sensitive(False)
        self.stack.set_sensitive(False)
        self.message.set_text(self.labels["busy"])

        def work():
            operation = action
            if action == "resources" and (path := values.pop("import_file", None)):
                if not path.is_file() or not 1 <= path.stat().st_size <= 2 * 1024 * 1024:
                    return {"error": "sharingInvalidFile"}, []
                imported = self.host.engine.execute({"operation": "addDocument", "name": path.name}, Event(), path)
                if imported.get("status") != 201:
                    key = imported.get("error")
                    return {"error": "sharingInvalidFile" if key == "invalidMedia" else key}, []
            if action == "start":
                error = self.host.start(self.site, **values)
                if error:
                    return {"error": error}, []
                operation = "view"
            elif action == "stop":
                self.host.stop()
                operation = "cancel"
            reply = self.host.manage(self.site[1], operation, **(values if operation == action else {}))
            choices = addresses() if not self.host.site and network else []
            return reply, choices

        self.worker.submit(work).add_done_callback(lambda future: GLib.idle_add(self.finish, future, action))

    def finish(self, future, action):
        self.pending = False
        if not (parent := self.get_transient_for()) or parent.closed:
            return False
        self.tabs.set_sensitive(True)
        self.stack.set_sensitive(True)
        parent.update_sharing()
        try:
            result, choices = future.result()
        except (OSError, ValueError, subprocess.SubprocessError):
            result, choices = {"error": "sharingFailed"}, []
        if "error" in result:
            self.message.set_text(self.labels.get(result["error"], self.labels["storageUnavailable"]))
            if not self.panel.get_first_child():
                self.button("refresh", self.run)
            return False
        for page in self.pages:
            while child := page.get_first_child():
                page.remove(child)
        self.scroll.get_vadjustment().set_value(0)
        data = result["data"]
        status = self.labels["sharingOff"]
        if self.host.site:
            status = f'{self.labels["sharingOn"]} · {self.host.origin}'
        if action == "write":
            self.title.set_text("")
            self.body.get_buffer().set_text("")
            self.operation = str(uuid4())
            status = self.labels["sharingSaved"]
        self.message.set_text(status)
        if self.panel == self.pages[0]:
            self.network(choices, data.get("code"), data.get("plants", False))
        elif self.panel == self.pages[1]:
            self.devices(data["devices"], data.get("resources"))
        else:
            self.journal(data["notes"])
        return False

    def network(self, choices, code, plants):
        if self.host.site and code:
            self.panel.append(text(self.labels["sharingWithPlants" if plants else "sharingJournalOnly"]))
            self.panel.append(text(self.labels["sharingQR"]))
            try:
                texture = qr_texture(f"{self.host.origin}/#native-pairing={code}")
                image = Gtk.Picture(paintable=texture, alternative_text=self.labels["sharingQRAlt"])
                self.panel.append(image)
            except (ImportError, ValueError, AttributeError, RuntimeError):
                self.message.set_text(self.labels["sharingQrError"])
            self.button("sharingCloseQR", self.run)
            self.invitation = GLib.timeout_add_seconds(300, self.expire)
        elif self.host.site:
            self.panel.append(text(self.labels["sharingActiveHint"]))
            self.button("sharingStop", lambda: self.run("stop"))
            self.panel.append(text(self.labels["sharingTrust"]))
            self.button("sharingExport", self.export)
            self.panel.append(text(self.labels["sharingPair"]))
            self.panel.append(text(self.labels["sharingPlantHint"]))
            self.button("sharingJournalOnly", lambda: self.run("invite"))
            self.button("sharingWithPlants", lambda: self.run("invitePlants"))
        elif choices:
            self.panel.append(text(self.labels["sharingHint"]))
            selected = self.address.get_selected_item()
            previous = selected.get_string() if selected else None
            self.address.set_model(Gtk.StringList.new(choices))
            self.address.set_selected(choices.index(previous) if previous in choices else 0)
            self.field("sharingAddress", self.address)
            self.field("sharingPort", self.port)
            self.button("sharingStart", lambda: self.run(
                "start", address=self.address.get_selected_item().get_string(), port=self.port.get_value_as_int()))
        else:
            self.panel.append(text(self.labels["sharingNoNetwork"]))
            self.button("refresh", self.run)

    def expire(self):
        self.invitation = 0
        self.run("cancel")
        return False

    def export(self):
        chooser = Gtk.FileChooserNative.new(self.labels["sharingExport"], self, Gtk.FileChooserAction.SAVE,
                                            self.labels["sharingExport"], self.labels["cancel"])
        chooser.set_current_name("Canabicultarr.cer")
        chooser.set_modal(True)

        def selected(dialog, response):
            try:
                if response == Gtk.ResponseType.ACCEPT and self.host.authority:
                    certificate = self.host.authority.read_bytes()
                    dialog.get_file().replace_contents(certificate, None, False, Gio.FileCreateFlags.PRIVATE, None)
                    self.message.set_text(self.labels["copySaved"])
            except (OSError, GLib.Error):
                self.message.set_text(self.labels["storageUnavailable"])
            finally:
                dialog.destroy()
                self.chooser = None
        chooser.connect("response", selected)
        self.chooser = chooser
        chooser.show()

    def import_file(self, show):
        dialog = Gtk.FileChooserNative.new(self.labels["sharingImport"], self, Gtk.FileChooserAction.OPEN,
                                           self.labels["sharingImport"], self.labels["cancel"])
        formats = Gtk.FileFilter()
        for mime in ("application/pdf", "image/jpeg", "image/png", "image/webp"):
            formats.add_mime_type(mime)
        dialog.add_filter(formats)

        def selected(picker, response):
            file = picker.get_file()
            if response == Gtk.ResponseType.ACCEPT and file and file.get_path():
                show(1, import_file=Path(file.get_path()))
            picker.destroy()

        dialog.connect("response", selected)
        dialog.show()

    def resources(self, devices, page):
        def show(number, **change):
            self.run("resources", id=page["id"], kind=page["kind"], page=str(number), **change)

        self.button("back", self.run)
        device = next(d for d in devices if d["id"] == page["id"])
        titles = {"stock": "sharingItems", "files": "sharingFiles", "plants": "sharingHistories"}
        title = self.labels[titles[page["kind"]]]
        self.panel.append(text(f'{device_name(device)} · {title}'))
        self.panel.append(text(self.labels["sharingHistoryHint" if page["kind"] == "plants" else "sharingResourceHint"]))
        if page["kind"] == "stock":
            self.panel.append(text(self.labels["sharingStockHint"]))
        if page["kind"] == "files":
            self.button("sharingImport", lambda: self.import_file(show))
        if not page["entries"]:
            self.panel.append(text(self.labels["sharingEmptyResources"]))
        number = page["page"]
        for row in page["entries"]:
            self.panel.append(text(row["label"]))
            if (enabled := row.get("management")) is not None:
                key = "sharingDisableStock" if enabled else "sharingEnableStock"
                change = {"disable" if enabled else "enable": row["id"]}
                button = self.button(key, lambda fields=change: show(number, **fields))
                button.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels[key]} · {row["label"]}'])
            key = "sharingRemove" if row["shared"] else "sharingAdd"
            change = {"remove" if row["shared"] else "grant": row["id"]}
            button = self.button(key, lambda fields=change: show(number, **fields))
            button.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels[key]} · {row["label"]}'])
        if number > 1:
            self.button("previous", lambda: show(number - 1))
        if page["more"]:
            self.button("next", lambda: show(number + 1))

    def devices(self, devices, page):
        if page:
            return self.resources(devices, page)
        self.button("refresh", self.run)
        if not devices:
            self.panel.append(text(self.labels["sharingNoDevices"]))
        else:
            self.panel.append(text(self.labels["sharingPlantHint"]))
        for device in devices:
            expires = datetime.fromisoformat(device["expiresAt"]).astimezone()
            self.panel.append(text(f'{device_name(device)} · {self.labels["expiry"]} · {display_date(expires, "%x %X")}'))
            workspace = device.get("workspace") is True
            summary = "sharingWithPlants" if device.get("plants") else "sharingJournalOnly"
            self.panel.append(text(self.labels["sharingWithWorkspace" if workspace else summary]))
            rename = self.button("sharingRename", lambda item=device: self.rename(item))
            rename.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels["sharingRename"]} · {device_name(device)}'])
            key = "sharingHidePlants" if device.get("plants") else "sharingGrantPlants"
            action = "hidePlants" if device.get("plants") else "sharePlants"
            if workspace:
                access = self.button(key, lambda item=device: self.confirm(item, "hidePlants"))
            else:
                access = self.button(key, lambda item=device, op=action: self.run(op, id=item["id"]))
            access.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels[key]} · {device_name(device)}'])
            if device.get("plants"):
                key = "sharingHideWorkspace" if workspace else "sharingGrantWorkspace"
                action = "hideWorkspace" if workspace else "shareWorkspace"
                access = self.button(key, lambda item=device, op=action: self.confirm(item, op))
                access.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels[key]} · {device_name(device)}'])
                self.button("sharingHistories", lambda item=device: self.run("resources", id=item["id"], kind="plants"))
            self.button("sharingItems", lambda item=device: self.run("resources", id=item["id"], kind="stock"))
            self.button("sharingFiles", lambda item=device: self.run("resources", id=item["id"], kind="files"))
            button = self.button("sharingRevoke", lambda item=device: self.confirm(item))
            button.update_property([Gtk.AccessibleProperty.LABEL], [f'{self.labels["sharingRevoke"]} · {device_name(device)}'])

    def rename(self, device):
        while child := self.panel.get_first_child():
            self.panel.remove(child)
        self.panel.append(text(device_name(device)))
        entry = Gtk.Entry(text=device["label"], max_length=80)
        self.field("deviceLabel", entry)
        self.button("cancel", self.run)
        self.button("save", lambda: self.run("renameDevice", id=device["id"], label=entry.get_text()))
        entry.grab_focus()

    def confirm(self, device, operation="revoke"):
        action, *messages = {
            "revoke": ("sharingRevoke", "sharingConfirm"),
            "shareWorkspace": ("sharingGrantWorkspace", "sharingConfirmWorkspace", "sharingWorkspaceHint"),
            "hideWorkspace": ("sharingHideWorkspace", "sharingConfirmHideWorkspace", "sharingHideWorkspaceHint"),
            "hidePlants": ("sharingHidePlants", "sharingHidePlantsWorkspaceHint"),
        }[operation]
        while child := self.panel.get_first_child():
            self.panel.remove(child)
        self.panel.append(text(device_name(device)))
        for key in messages:
            self.panel.append(text(self.labels[key]))
        self.scroll.get_vadjustment().set_value(0)
        self.button("cancel", self.run)
        self.button(action, lambda: self.run(operation, id=device["id"]))

    def journal(self, notes):
        self.field("noteTitle", self.title)
        self.field("noteBody", self.body)
        self.button("queueNote", self.save)
        self.button("refresh", self.run)
        if not notes:
            self.panel.append(text(self.labels["emptyServerJournal"]))
        for note in notes:
            self.panel.append(text(f'{note["title"]} · {timestamp(note["occurredAt"])}'))
            self.panel.append(text(note["body"]))

    def save(self):
        buffer = self.body.get_buffer()
        self.run("write", title=self.title.get_text(), body=buffer.get_text(*buffer.get_bounds(), False),
                 operationId=self.operation)

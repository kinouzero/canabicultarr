"""Read local Bluetooth sensors on demand. No radio identifier enters the profile."""
import asyncio
import ctypes as c
import json
import math
import threading

from gi.repository import GLib, Gtk

from connection import column, text
from display_locale import display_number


def uuid(number):
    return f"0000{number:04x}-0000-1000-8000-00805f9b34fb"


class SensorReader:
    def __init__(self, library):
        library.cana_v1_ble_channels.restype = c.c_void_p
        raw = library.cana_v1_ble_channels()
        if not raw:
            raise OSError("Sensor catalog unavailable")
        try:
            self.channels = json.loads(c.string_at(raw))
        finally:
            library.cana_v1_free(raw)
        self.services = list(dict.fromkeys(uuid(ch["service"]) for ch in self.channels))
        self.decode = library.cana_v1_ble_value
        self.decode.argtypes = [c.c_int32, c.c_char_p, c.c_int32]
        self.decode.restype = c.c_double

    async def perform(self, driver, device):
        if device is None:
            results = await driver.BleakScanner.discover(timeout=8, return_adv=True, service_uuids=self.services)
            devices = []
            for probe, advertisement in results.values():
                name = advertisement.local_name or probe.name or ""
                name = "".join(char for char in name[:120] if char.isprintable()).strip()
                devices.append((probe, name, advertisement.rssi))
                if len(devices) >= 100:
                    break
            return ("bleChoose" if devices else "bleEmpty"), devices

        sample = []
        async with driver.BleakClient(device, timeout=12, services=self.services) as link:
            for channel in self.channels:
                service = link.services.get_service(uuid(channel["service"]))
                char = service.get_characteristic(uuid(channel["characteristic"])) if service else None
                if char is None or "read" not in char.properties:
                    continue
                raw = bytes(await link.read_gatt_char(char))
                value = self.decode(channel["characteristic"], raw, len(raw))
                if not math.isfinite(value):
                    return "bleInvalid", []
                sample.append((channel, value))
        return (None if sample else "bleUnsupported"), sample

    async def run(self, device, cancelled):
        try:
            import bleak
            from bleak.exc import BleakError
        except ImportError:
            return "bleLinux", []
        try:
            if cancelled.is_set():
                return "cancelled", []
            job = asyncio.create_task(self.perform(bleak, device))
            try:
                async with asyncio.timeout(20):
                    while not job.done():
                        if cancelled.is_set():
                            return "cancelled", []
                        await asyncio.wait([job], timeout=0.1)
                    return job.result()
            finally:
                if not job.done():
                    job.cancel()
                    await asyncio.gather(job, return_exceptions=True)
        except PermissionError:
            return "bleDenied", []
        except (FileNotFoundError, ConnectionRefusedError):
            return "bleMissing", []
        except (BleakError, OSError, ValueError, RuntimeError) as error:
            # Driver messages may include private addresses. Only expose localized error keys.
            code = getattr(error, "dbus_error", "")
            if code in ("org.bluez.Error.NotAuthorized", "org.freedesktop.DBus.Error.AccessDenied"):
                return "bleDenied", []
            if code == "org.freedesktop.DBus.Error.ServiceUnknown" or str(error) == "No Bluetooth adapters found.":
                return "bleMissing", []
            if code == "org.bluez.Error.NotReady" or str(error) == "No powered Bluetooth adapters found.":
                return "bleOff", []
            return ("bleLost" if device else "bleUnavailable"), []


class SensorWindow(Gtk.Window):
    def __init__(self, owner):
        self.labels = owner.labels
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=460, default_height=460, title=self.labels["bleTitle"])
        self.reader = SensorReader(owner.engine.lib)
        self.pending = None
        self.timer = None
        self.last = None
        self.panel = column()
        self.panel.set_margin_start(20)
        self.panel.set_margin_end(20)
        self.panel.set_margin_top(20)
        self.panel.set_margin_bottom(20)
        self.set_child(self.panel)
        self.panel.append(text(self.labels["bleHint"]))
        self.scan = Gtk.Button(label=self.labels["bleScan"])
        self.scan.connect("clicked", lambda _: self.start(None))
        self.panel.append(self.scan)
        self.repeat = Gtk.CheckButton(child=text(self.labels["bleRepeat"]))
        self.repeat.connect("toggled", self.schedule)
        self.panel.append(self.repeat)
        self.status = text()
        self.panel.append(self.status)
        self.rows = column()
        scroll = Gtk.ScrolledWindow(vexpand=True)
        scroll.set_child(self.rows)
        self.panel.append(scroll)
        self.connect("hide", self.stop)

    def schedule(self, *_):
        if self.timer is not None:
            GLib.source_remove(self.timer)
            self.timer = None
        if self.last and self.repeat.get_active():
            self.timer = GLib.timeout_add_seconds(60, self.refresh)

    def refresh(self):
        self.timer = None
        if self.last and not self.pending and self.get_visible():
            self.start(*self.last)
        return GLib.SOURCE_REMOVE

    def stop(self, *_):
        self.last = None
        self.schedule()
        if self.pending:
            self.pending.set()
            self.pending = None

    def start(self, device, output=None):
        self.last = None
        self.schedule()
        if self.pending:
            self.pending.set()
            self.scan.set_sensitive(False)
            return
        if device is None:
            while child := self.rows.get_first_child():
                self.rows.remove(child)
        else:
            for box in self.rows:
                box.get_last_child().set_text("")
        self.status.set_text(self.labels["bleScanning" if device is None else "bleReading"])
        self.scan.set_label(self.labels["cancel"])
        self.rows.set_sensitive(False)
        cancel = self.pending = threading.Event()

        def run():
            try:
                reply = asyncio.run(self.reader.run(device, cancel))
            except Exception:
                # A failed platform callback must not leave the window locked.
                reply = ("bleLost" if device else "bleUnavailable"), []
            GLib.idle_add(self.finish, cancel, output, reply, device)

        threading.Thread(target=run, daemon=True).start()

    def finish(self, cancel, output, reply, device=None):
        if cancel is not self.pending:
            return False
        self.pending = None
        self.scan.set_label(self.labels["bleScan"])
        self.scan.set_sensitive(True)
        self.rows.set_sensitive(True)
        status, rows = ("cancelled", []) if cancel.is_set() else reply
        self.status.set_text(self.labels[status] if status else "")
        if output is not None:
            if status is None and rows:
                self.last = (device, output)
                self.schedule()
            output.set_text("\n".join(
                f"{self.labels[ch['kind']]}   {display_number(format(value, 'g'))} {ch['unit']}" for ch, value in rows
            ))
        else:
            for probe, name, rssi in rows:
                box = column()
                result = text()
                title = f"{name or self.labels['bleUnnamed']} · {rssi} dBm"
                button = Gtk.Button()
                button.set_child(text(f"{title}  ·  {self.labels['bleRead']}"))
                button.connect("clicked", lambda _, d=probe, view=result: self.start(d, view))
                box.append(button)
                box.append(result)
                self.rows.append(box)
        return False

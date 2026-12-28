"""Local image preview and analysis. Photos stay in memory for this window only."""

import math
from io import BytesIO
from pathlib import Path

from gi.repository import Gdk, GLib, Gtk, Pango

from display_locale import display_date, display_number
from PIL import Image, ImageDraw, ImageOps


def read_frame(path, bounds=(1280, 1280)):
    if not path.is_file() or not 0 < path.stat().st_size <= 32 * 1024 * 1024:
        raise ValueError("Invalid photo")
    return decode_frame(path, bounds)


def decode_frame(source, bounds, max_pixels=64_000_000):
    with Image.open(source, formats=("JPEG", "PNG", "WEBP")) as image:
        if not 0 < image.width * image.height <= max_pixels:
            raise ValueError("Invalid photo dimensions")
        image.thumbnail(bounds)
        frame = ImageOps.exif_transpose(image).convert("RGBA")
        return frame.tobytes(), frame.width, frame.height


def memory_thumbnail(data, bounds, max_pixels=64_000_000):
    try:
        return decode_frame(BytesIO(data), bounds, max_pixels)
    except (OSError, ValueError, KeyError, SyntaxError, Image.DecompressionBombError):
        return None


def thumbnail(path, bounds):
    try:
        return read_frame(Path(path), bounds)
    except (OSError, ValueError, KeyError, SyntaxError, Image.DecompressionBombError):
        return None


def texture(frame):
    pixels, width, height = frame
    return Gdk.MemoryTexture.new(width, height, Gdk.MemoryFormat.R8G8B8A8, GLib.Bytes.new(pixels), width * 4)


class PhotoPreview(Gtk.Window):
    def __init__(self, owner, name, path, link=None, link_label="linkPhoto"):
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=840, default_height=620, title=owner.labels["photo"])
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16, margin_end=16,
                       margin_top=16, margin_bottom=16)
        self.set_child(root)
        self.picture = Gtk.Picture(vexpand=True, can_shrink=True, alternative_text=name)
        self.status = Gtk.Label(label=owner.labels["busy"], wrap=True)
        self.filename = Gtk.Label(label=name, tooltip_text=name, selectable=True, hexpand=True,
                                  xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE)
        self.dismiss = Gtk.Button(label=owner.labels["close"])
        self.dismiss.connect("clicked", lambda _: self.close())
        footer = Gtk.Box(spacing=12)
        footer.append(self.filename)
        footer.append(self.dismiss)
        self.link = Gtk.Button(label=owner.labels[link_label], css_classes=["suggested-action"],
                               visible=link is not None, sensitive=False)
        if link:
            def confirm(_):
                self.close()
                link()
            self.link.connect("clicked", confirm)
        footer.append(self.link)
        root.append(self.picture)
        root.append(self.status)
        root.append(footer)
        self.set_default_widget(self.dismiss)
        self.set_focus(self.dismiss)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self.shortcut)
        self.add_controller(keys)
        self.pending = owner.worker.submit(thumbnail, path, (1600, 1600))
        self.pending.add_done_callback(lambda job: GLib.idle_add(self.finish, job))

    def shortcut(self, _, key, code, state):
        if key == Gdk.KEY_Escape:
            self.close()
            return True
        return False

    def finish(self, job):
        self.pending = None
        if not self.get_visible():
            return False
        if frame := job.result():
            self.picture.set_paintable(texture(frame))
            self.link.set_sensitive(True)
            self.status.set_visible(False)
        else:
            self.status.set_text(self.get_transient_for().labels["missingFile"])
        return False


class LightReference(Gtk.Box):
    def __init__(self, owner, key, output, references):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=4)
        self.key = key
        self.references = references
        self.estimate = owner.engine.lib.cana_v1_estimate
        self.output = owner.labels[output]
        self.invalid = owner.labels["invalidReference"]
        labels = owner.labels
        self.append(Gtk.Label(label=labels[key], wrap=True, xalign=0))
        line = Gtk.Box(spacing=8)
        self.value = Gtk.Entry(hexpand=True, max_length=32, width_chars=8, input_purpose=Gtk.InputPurpose.NUMBER)
        self.value.update_property([Gtk.AccessibleProperty.LABEL], [labels[key]])
        if key in self.references:
            self.value.set_text(display_number(str(self.references[key][1])))
        self.apply = Gtk.Button(label=labels["setReference"])
        self.apply.connect("clicked", self.calibrate)
        self.value.connect("activate", lambda _: self.calibrate() if self.apply.get_sensitive() else None)
        self.clear = Gtk.Button(icon_name="edit-clear-symbolic", tooltip_text=labels["clearReference"])
        self.clear.connect("clicked", self.reset)
        for control, name in ((self.apply, "setReference"), (self.clear, "clearReference")):
            control.update_property([Gtk.AccessibleProperty.LABEL], [f'{labels[name]} · {labels[key]}'])
        line.append(self.value)
        line.append(self.apply)
        line.append(self.clear)
        self.append(line)
        self.result = Gtk.Label(wrap=True, xalign=0, selectable=True)
        self.append(self.result)
        self.display(0)

    def display(self, signal):
        self.signal = signal
        valid = math.isfinite(signal) and signal > 0
        self.apply.set_sensitive(valid)
        self.clear.set_sensitive(self.key in self.references)
        estimate = self.estimate(signal, *self.references[self.key]) if valid and self.key in self.references else math.nan
        value = display_number(f"{estimate:.5g}") if math.isfinite(estimate) else "—"
        self.result.set_text(f"{self.output} · {value}")

    def calibrate(self, *_):
        try:
            value = float(self.value.get_text().strip().replace(",", "."))
        except ValueError:
            value = math.nan
        if not math.isfinite(value) or value <= 0 or not self.apply.get_sensitive():
            self.result.set_text(self.invalid)
            return
        self.references[self.key] = (self.signal, value)
        self.display(self.signal)

    def reset(self, *_):
        self.references.pop(self.key, None)
        self.value.set_text("")
        self.display(self.signal)


def read_illuminance(root=Path("/sys/bus/iio/devices")):
    """Read processed lux or a scaled illuminance channel. Never use raw counts as lux."""
    def number(path):
        with path.open(encoding="ascii") as source:
            return float(source.read(64).strip())

    for device in sorted(root.glob("iio:device*")):
        for path in sorted(device.glob("in_illuminance*")):
            channel, _, kind = path.name.rpartition("_")
            index = channel.removeprefix("in_illuminance")
            if (index and not index.isdecimal()) or kind not in {"input", "raw"}:
                continue
            try:
                lux = number(path)
                if kind == "raw":
                    def attribute(name):
                        specific = device / f"{channel}_{name}"
                        return specific if specific.exists() else device / f"in_illuminance_{name}"

                    offset = attribute("offset")
                    scale = number(attribute("scale"))
                    if scale <= 0 or not math.isfinite(scale):
                        continue
                    lux = (lux + (number(offset) if offset.exists() else 0)) * scale
                if math.isfinite(lux) and lux >= 0:
                    return lux
            except (OSError, ValueError):
                continue
    return None


class ImageToolsWindow(Gtk.Window):
    def __init__(self, owner, references=None):
        self.labels = labels = owner.labels
        self.owner = owner
        self.frame = self.pending = self.chooser = None
        self.closed = False
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=460, default_height=560, title=labels["nativeTools"])
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16, margin_end=16,
                       margin_top=16, margin_bottom=16)
        self.set_child(Gtk.ScrolledWindow(child=root, hscrollbar_policy=Gtk.PolicyType.NEVER))
        self.tabs = Gtk.Stack()
        for key, hint in (("trichomeTool", "visualHint"), ("lightTool", "ambientLightHint")):
            self.tabs.add_titled(Gtk.Label(label=labels[hint], xalign=0, wrap=True), key, labels[key])
        self.tabs.connect("notify::visible-child-name", self.change_mode)
        self.switcher = Gtk.StackSwitcher(stack=self.tabs, halign=Gtk.Align.CENTER)
        root.append(self.switcher)
        root.append(self.tabs)
        buttons = Gtk.Box(spacing=10)
        self.pick = Gtk.Button(label=labels["pickImage"], css_classes=["suggested-action"])
        self.pick.connect("clicked", self.choose)
        buttons.append(self.pick)
        self.timer = self.reading = None
        self.spinner = Gtk.Spinner()
        buttons.append(self.spinner)
        root.append(buttons)
        self.preview = Gtk.Picture(vexpand=True, can_shrink=True, height_request=140)
        root.append(self.preview)
        self.results = Gtk.Label(xalign=0, selectable=True, wrap=True, visible=False, css_classes=["heading"])
        root.append(self.results)
        self.issue = Gtk.Label(xalign=0, wrap=True, visible=False, css_classes=["warning"])
        root.append(self.issue)
        self.photos = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        root.append(self.photos)
        self.markers = Gtk.CheckButton(label=labels["toolMarkers"], active=True, visible=False)
        self.markers.connect("toggled", self.draw_heads)
        self.photos.append(self.markers)
        self.legend = Gtk.Label(label=labels["toolLegend"], xalign=0, wrap=True, visible=False)
        self.photos.append(self.legend)
        self.photos.append(Gtk.Label(label=labels["toolGallery"], xalign=0, css_classes=["heading"]))
        self.photos.append(Gtk.Label(label=labels["toolGalleryInfo"], xalign=0, wrap=True))
        self.gallery = []
        self.selected = self.report = None
        self.editor = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, visible=False)
        self.photos.append(self.editor)
        self.plant = Gtk.Entry(placeholder_text=labels["toolPlant"], max_length=120)
        self.note = Gtk.Entry(placeholder_text=labels["toolNote"], max_length=500)
        for field in (self.plant, self.note):
            field.update_property([Gtk.AccessibleProperty.LABEL], [field.get_placeholder_text()])
        self.save_result = Gtk.Button(label=labels["toolSave"], sensitive=False)
        self.plant.connect("changed", lambda field: self.save_result.set_sensitive(bool(field.get_text().strip())))
        self.save_result.connect("clicked", self.save_observation)
        for widget in (self.plant, self.note, self.save_result):
            self.editor.append(widget)
        self.more = Gtk.Label(label=labels["toolFull"], xalign=0, wrap=True, visible=False)
        self.photos.append(self.more)
        self.gallery_box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.photos.append(self.gallery_box)
        self.calibration = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, visible=False)
        self.calibration.append(Gtk.Label(label=labels["referenceHint"], xalign=0, wrap=True))
        references = owner.light_references if references is None else references
        self.ppfd = LightReference(owner, "referencePpfd", "estimatePpfd", references)
        self.calibration.append(self.ppfd)
        root.append(self.calibration)
        close = Gtk.Button(label=labels["close"], halign=Gtk.Align.END)
        close.connect("clicked", lambda _: self.close())
        root.append(close)
        self.connect("close-request", self.close_request)

    def close_request(self, *_):
        self.closed = True
        self.stop_sensor()
        if self.chooser:
            self.chooser.destroy()
        if self.pending:
            self.pending.cancel()
        self.frame = self.selected = self.report = None
        self.preview.set_paintable(None)
        self.gallery.clear()
        self.show_gallery()
        self.plant.set_text("")
        self.note.set_text("")
        return False

    def draw_heads(self, *_):
        if not self.frame or not self.report:
            return
        heads = self.report["heads"]
        self.markers.set_visible(bool(heads))
        self.legend.set_visible(bool(heads) and self.markers.get_active())
        if self.legend.get_visible():
            data, w, h = self.frame
            image = Image.frombytes("RGBA", (w, h), data)
            draw = ImageDraw.Draw(image)
            width = max(1, max(w, h) // 420)
            for head in heads:
                x, y, radius = (head[key] for key in ("x", "y", "radius"))
                color = "#%06x" % head["rgb"]
                draw.ellipse((x - radius, y - radius, x + radius, y + radius), outline="black", width=width + 1)
                draw.ellipse((x - radius, y - radius, x + radius, y + radius), outline=color, width=width)
            self.preview.set_paintable(texture((image.tobytes(), w, h)))
        else:
            self.preview.set_paintable(texture(self.frame))

    def show_editor(self):
        editable = self.frame is not None and not self.selected
        self.editor.set_visible(editable and len(self.gallery) < 5)
        self.more.set_visible(editable and len(self.gallery) == 5)

    def save_observation(self, *_):
        name = self.plant.get_text().strip()
        if self.pending or not name or not self.frame or self.selected or len(self.gallery) >= 5:
            return
        data, w, h = self.frame
        image = Image.frombytes("RGBA", (w, h), data)
        image.thumbnail((72, 72))
        preview = texture((image.tobytes(), image.width, image.height))
        self.selected = (name, self.note.get_text().strip(), self.frame, self.report,
                         display_date(GLib.DateTime.new_now_local(), "%x %X"), preview)
        self.gallery.insert(0, self.selected)
        self.show_gallery()

    def open_observation(self, _, entry):
        self.selected = entry
        self.plant.set_text(entry[0])
        self.frame, self.report = entry[2:4]
        self.preview.set_alternative_text(entry[0])
        self.present_analysis()
        self.show_editor()

    def remove_observation(self, _, entry):
        self.gallery.remove(entry)
        if entry is self.selected:
            self.selected = self.frame = self.report = None
            self.preview.set_paintable(None)
            for widget in (self.results, self.issue, self.legend, self.markers):
                widget.set_visible(False)
        self.show_gallery()

    def show_gallery(self):
        self.show_editor()
        while child := self.gallery_box.get_first_child():
            self.gallery_box.remove(child)
        for name in sorted({entry[0] for entry in self.gallery}):
            self.gallery_box.append(Gtk.Label(label=name, wrap=True, xalign=0, css_classes=["heading"]))
            for entry in self.gallery:
                if entry[0] != name:
                    continue
                row = Gtk.Box(spacing=8)
                content = Gtk.Box(spacing=8)
                content.append(Gtk.Picture(paintable=entry[5], width_request=56))
                caption = entry[4] + " · " + self.labels[entry[3]["stage"] or "unknownStage"]
                content.append(Gtk.Label(label=caption + ("\n" + entry[1] if entry[1] else ""), xalign=0, wrap=True))
                button = Gtk.Button(child=content, hexpand=True)
                button.connect("clicked", self.open_observation, entry)
                remove = Gtk.Button(icon_name="user-trash-symbolic", tooltip_text=self.labels["toolForget"])
                remove.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["toolForget"]])
                remove.connect("clicked", self.remove_observation, entry)
                row.append(button)
                row.append(remove)
                self.gallery_box.append(row)

    def choose(self, *_):
        dialog = Gtk.FileChooserNative.new(self.labels["pickImage"], self, Gtk.FileChooserAction.OPEN,
                                           self.labels["choose"], self.labels["cancel"])
        images = Gtk.FileFilter()
        for mime in ("image/jpeg", "image/png", "image/webp"):
            images.add_mime_type(mime)
        dialog.set_modal(True)
        dialog.add_filter(images)
        self.chooser = dialog

        def selected(chooser, response):
            if response == Gtk.ResponseType.ACCEPT and not self.closed:
                photo = chooser.get_file()
                path = photo and photo.get_path()
                if path:
                    self.analyze(Path(path))
                else:
                    self.show_error()
            chooser.destroy()
            self.chooser = None

        dialog.connect("response", selected)
        dialog.show()

    def stop_sensor(self):
        if self.timer:
            GLib.source_remove(self.timer)
            self.timer = None
        if self.reading:
            self.reading.cancel()
            self.reading = None
        self.calibration.set_visible(False)
        self.ppfd.display(0)

    def poll_sensor(self):
        if self.closed or self.owner.closed or self.tabs.get_visible_child_name() != "lightTool":
            self.timer = None
            return False
        if self.reading is None:
            self.reading = self.owner.worker.submit(read_illuminance)
            self.reading.add_done_callback(lambda job: GLib.idle_add(
                self.display_lux, job, priority=GLib.PRIORITY_DEFAULT))
        return True

    def display_lux(self, job):
        if job is not self.reading or self.closed or self.owner.closed:
            return False
        self.reading = None
        try:
            lux = job.result()
        except OSError:
            lux = None
        self.issue.set_visible(lux is None)
        self.results.set_visible(lux is not None)
        if lux is None:
            self.stop_sensor()
            self.results.set_text("")
            self.issue.set_text(self.labels["ambientLightUnavailable"])
        else:
            self.results.set_text(f'{self.labels["ambientLightLux"]} · {display_number(f"{lux:.6g}")}')
            self.ppfd.display(lux)
            self.calibration.set_visible(True)
        return False

    def change_mode(self, *_):
        self.stop_sensor()
        light = self.tabs.get_visible_child_name() == "lightTool"
        self.pick.set_visible(not light)
        self.preview.set_visible(not light)
        self.photos.set_visible(not light)
        self.issue.set_visible(False)
        self.results.set_visible(light)
        if light:
            self.results.set_text(self.labels["ambientLightWaiting"])
            self.timer = GLib.timeout_add(750, self.poll_sensor)
            self.poll_sensor()
        elif self.frame:
            self.analyze()

    def analyze(self, path=None):
        if self.pending or self.closed or self.tabs.get_visible_child_name() != "trichomeTool":
            return
        frame = self.frame
        engine = self.owner.engine

        def worker():
            pixels = read_frame(path) if path else frame
            return pixels, engine.analyze_image(*pixels, True)

        self.switcher.set_sensitive(False)
        self.photos.set_sensitive(False)
        self.pick.set_sensitive(False)
        self.results.set_visible(False)
        self.issue.set_visible(False)
        self.spinner.start()
        self.pending = self.owner.worker.submit(worker)
        self.pending.add_done_callback(lambda job: GLib.idle_add(
            self.finish, job, path, priority=GLib.PRIORITY_DEFAULT))

    def show_error(self):
        self.frame = self.report = self.selected = None
        self.show_editor()
        self.markers.set_visible(False)
        self.legend.set_visible(False)
        self.preview.set_paintable(None)
        self.results.set_visible(False)
        self.issue.set_text(self.labels["photoError"])
        self.issue.set_visible(True)

    def finish(self, job, path):
        self.pending = None
        if self.closed or self.owner.closed:
            return False
        self.spinner.stop()
        self.pick.set_sensitive(True)
        self.photos.set_sensitive(True)
        self.switcher.set_sensitive(True)
        if self.tabs.get_visible_child_name() != "trichomeTool":
            return False
        try:
            self.frame, self.report = job.result()
            if path:
                self.selected = None
                self.note.set_text("")
                self.preview.set_alternative_text(path.name)
            self.present_analysis()
            self.show_editor()
        except (OSError, ValueError, KeyError, SyntaxError, Image.DecompressionBombError):
            self.show_error()
        return False

    def present_analysis(self):
        self.issue.set_visible(False)
        self.draw_heads()
        data = self.report
        labels = self.labels
        stage = labels[data["stage"] or "unknownStage"]
        quality = labels[data["quality"] or "photoInsufficient"]
        text = (f'{stage} · {quality}\n'
                f'{labels["clearHeads"]} {data["clear"]} · {labels["milkyHeads"]} {data["milky"]}\n'
                f'{labels["amberHeads"]} {data["amber"]} · {labels["unknownHeads"]} {data["unknown"]}')
        self.results.set_text(text)
        self.results.set_visible(True)
        if data["issue"]:
            self.issue.set_text(labels[data["issue"]])
            self.issue.set_visible(True)

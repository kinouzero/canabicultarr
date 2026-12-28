"""Edit the device's light and dark colors without publishing unfinished changes."""

import re

from gi.repository import Gdk, GLib, Gtk

DEFAULT_COLORS = ("#607B45", "#F6F8F3", "#FFFFFF", "#9BBF7F", "#111812", "#1B241D")
ROLES = ("paletteAccent", "paletteCanvas", "paletteSurface")


def normalize(value):
    value = value.strip().removeprefix("#")
    return "#" + value.upper() if re.fullmatch("[0-9a-fA-F]{6}", value) else None


def luminance(color):
    def linear(channel):
        return channel / 12.92 if channel <= 0.04045 else ((channel + 0.055) / 1.055) ** 2.4

    return sum(weight * linear(int(color[i:i + 2], 16) / 255)
               for weight, i in zip((0.2126, 0.7152, 0.0722), (1, 3, 5), strict=True))


def palette_error(colors):
    if len(colors) != 6 or not all(colors):
        return "paletteInvalid"
    if min(map(luminance, colors[1:3])) < 0.65 or max(map(luminance, colors[4:])) > 0.08:
        return "paletteContrast"
    return None


def active_colors(colors, dark):
    accent, canvas, surface = colors[3:] if dark else colors[:3]
    # Keep accent text legible on both backgrounds, retaining the exact input for later edits.
    limit = (max if dark else min)(luminance(canvas), luminance(surface))
    start = [int(accent[i:i + 2], 16) for i in (1, 3, 5)]
    for step in range(20):
        level = luminance(accent)
        if (max(level, limit) + 0.05) / (min(level, limit) + 0.05) >= 4.5:
            break
        accent = "#" + "".join(f"{round(c + (255 * dark - c) * (step + 1) / 20):02X}" for c in start)
    return accent, canvas, surface, "black" if luminance(accent) > 0.179 else "white"


def load_palette(path, choices):
    try:
        with path.open(encoding="ascii") as stream:
            data = stream.read(129)
            parts = data.split() if len(data) <= 128 else []
    except (OSError, UnicodeError):
        parts = []
    if len(parts) == 1 and parts[0] in choices:
        return parts[0], DEFAULT_COLORS
    if len(parts) == 7 and parts[0] in choices:
        colors = tuple(map(normalize, parts[1:]))
        if not palette_error(colors):
            return parts[0], colors
    return choices[0], DEFAULT_COLORS


def save_palette(owner, choice, colors):
    path = owner.engine.directory / "palette"
    # The selected preset and the last custom palette must change atomically.
    if choice == "botanical" and colors == DEFAULT_COLORS:
        path.unlink(missing_ok=True)
    else:
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        data = choice if colors == DEFAULT_COLORS else "\n".join((choice, *colors))
        GLib.file_set_contents(str(path), data.encode("ascii"))
    owner.palette, owner.custom_colors = choice, colors


class PaletteWindow(Gtk.Window):
    def __init__(self, about):
        self.labels = labels = about.owner.labels
        self.about = about
        super().__init__(transient_for=about, modal=True, destroy_with_parent=True,
                         default_width=460, title=labels["paletteEdit"])
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14, margin_start=20,
                      margin_end=20, margin_top=18, margin_bottom=18)
        self.set_child(Gtk.ScrolledWindow(child=box, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                         max_content_height=540, propagate_natural_height=True))
        grid = Gtk.Grid(column_spacing=16, row_spacing=10, column_homogeneous=True)
        box.append(grid)
        self.entries, self.swatches = [], []
        self.css = Gtk.CssProvider()
        self.updating = True
        for column, mode in enumerate(("themeLight", "themeDark")):
            grid.attach(Gtk.Label(label=labels[mode], xalign=0, css_classes=["heading"]), column, 0, 1, 1)
            preview = Gtk.Box(css_classes=[mode])
            card = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, hexpand=True, css_classes=[mode + "Card"])
            sample = Gtk.Label(label=labels["palettePreview"], css_classes=[mode + "Accent"])
            for widget in (preview, card, sample):
                widget.get_style_context().add_provider(self.css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
            card.append(sample)
            preview.append(card)
            grid.attach(preview, column, 1, 1, 1)
            for row, key in enumerate(ROLES):
                name = f"{labels[mode]} · {labels[key]}"
                line = Gtk.Box(spacing=8)
                entry = Gtk.Entry(width_chars=8, hexpand=True)
                entry.update_property([Gtk.AccessibleProperty.LABEL], [name])
                button = Gtk.ColorDialogButton(dialog=Gtk.ColorDialog(title=name, with_alpha=False))
                button.update_property([Gtk.AccessibleProperty.LABEL], [name])
                button.set_tooltip_text(name)
                label = Gtk.Label(label=labels[key], xalign=0, mnemonic_widget=entry)
                grid.attach(label, column, 2 + row * 2, 1, 1)
                line.append(button)
                line.append(entry)
                grid.attach(line, column, 3 + row * 2, 1, 1)
                self.entries.append(entry)
                self.swatches.append(button)
                entry.connect("changed", self.refresh)
                button.connect("notify::rgba", self.choose_color, entry)
        self.message = Gtk.Label(xalign=0, wrap=True, max_width_chars=42)
        box.append(self.message)
        buttons = Gtk.Box(spacing=8)
        self.reset = Gtk.Button(label=labels["paletteReset"], halign=Gtk.Align.START, hexpand=True)
        self.reset.connect("clicked", lambda _: self.fill(DEFAULT_COLORS))
        cancel = Gtk.Button(label=labels["cancel"])
        cancel.connect("clicked", lambda _: self.close())
        self.save = Gtk.Button(label=labels["save"], css_classes=["suggested-action"])
        self.save.connect("clicked", self.commit)
        for button in (self.reset, cancel, self.save):
            buttons.append(button)
        box.append(buttons)
        self.fill(about.owner.custom_colors)

    def choose_color(self, button, _, entry):
        if not self.updating:
            color = button.get_rgba()
            entry.set_text("#" + "".join(f"{round(c * 255):02X}" for c in (color.red, color.green, color.blue)))

    def fill(self, colors):
        self.updating = True
        for entry, color in zip(self.entries, colors, strict=True):
            entry.set_text(color)
        self.updating = False
        self.refresh()

    def refresh(self, *_):
        if self.updating:
            return
        colors = tuple(normalize(entry.get_text()) for entry in self.entries)
        self.updating = True
        for color, button in zip(colors, self.swatches, strict=True):
            if color:
                rgba = Gdk.RGBA()
                rgba.parse(color)
                button.set_rgba(rgba)
        self.updating = False
        error = palette_error(colors)
        self.save.set_sensitive(not error)
        self.message.set_text(self.labels[error or "paletteHint"])
        self.message.set_css_classes(["error"] if error else ["dim-label"])
        if error:
            return
        rules = []
        for dark, mode in enumerate(("themeLight", "themeDark")):
            accent, canvas, surface, text = active_colors(colors, dark)
            rules.append(f"""
                .{mode} {{ background: {canvas}; border-radius: 12px; padding: 10px; }}
                .{mode}Card {{ background: {surface}; border-radius: 8px; padding: 12px; }}
                .{mode}Accent {{ background: {accent}; color: {text}; border-radius: 6px; padding: 7px; }}
            """)
        self.css.load_from_data("".join(rules).encode())

    def commit(self, *_):
        colors = tuple(normalize(entry.get_text()) for entry in self.entries)
        if palette_error(colors):
            return
        try:
            self.about.use_custom_palette(colors)
        except (OSError, GLib.Error):
            self.message.set_text(self.labels["paletteWriteError"])
            self.message.set_css_classes(["error"])
            return
        self.close()

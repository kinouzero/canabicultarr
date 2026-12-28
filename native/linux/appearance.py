"""Appearance preferences and installed package information."""

from pathlib import Path
from threading import Thread

from gi.repository import GLib, Gtk

from custom_palette import PaletteWindow, active_colors, load_palette, save_palette
from display_locale import LANGUAGES, language, load_choice

THEMES = ("system", "light", "dark")
PALETTES = {
    "botanical": ("#607b45", "#577740"),
    "ocean": ("#256c94", "#28779e"),
    "terracotta": ("#a65539", "#a95f40"),
    "slate": ("#586681", "#596e91"),
}
PALETTE_CHOICES = (*PALETTES, "custom")
RELEASES = "https://github.com/kinouzero/canabicultarr/releases"


def with_icon(symbol, title, widget=None):
    if symbol and widget is not None and widget.create_pango_layout(symbol).get_unknown_glyphs_count():
        return title
    return f"{symbol}  {title}" if symbol else title


def apply_theme(theme):
    settings = Gtk.Settings.get_default()
    key = "gtk-application-prefer-dark-theme"
    if theme == "system":
        settings.reset_property(key)
    else:
        settings.set_property(key, theme == "dark")


def restore_theme(directory):
    theme = load_choice(directory / "appearance", THEMES)
    apply_theme(theme)
    return theme


def apply_palette(owner):
    settings = Gtk.Settings.get_default()
    theme = settings.get_property("gtk-theme-name").lower()
    dark = settings.get_property("gtk-application-prefer-dark-theme") or theme.endswith("-dark")
    if theme.startswith("highcontrast"):
        owner.palette_css.load_from_data(b"")
        return
    if owner.palette == "custom":
        color, canvas, surface, foreground = active_colors(owner.custom_colors, dark)
        custom = f"""
            @define-color theme_bg_color {canvas};
            @define-color theme_base_color {surface};
            window.background {{ background-color: {canvas}; }}
            list, listview, entry, textview, textview text, frame > box {{ background-color: {surface}; }}
        """
    else:
        color = PALETTES[owner.palette][int(dark)]
        foreground = "white"
        custom = "window.background { background-color: mix(@theme_bg_color, @accent_bg_color, 0.06); }"
    css = f"""
        @define-color accent_bg_color {color};
        @define-color accent_fg_color {foreground};
        @define-color theme_selected_bg_color {color};
        @define-color theme_selected_fg_color {foreground};
        {custom}
        button.suggested-action:not(:disabled), switch:checked:not(:disabled), check:checked:not(:disabled) {{
            background-image: none; background-color: {color}; color: {foreground};
        }}
        button.suggested-action:hover {{ background-color: shade({color}, {1.10 if foreground == "black" else 0.90}); }}
        button.suggested-action:active {{ background-color: shade({color}, {1.20 if foreground == "black" else 0.80}); }}
        .accent {{ color: mix(@theme_fg_color, {color}, 0.40); }}
        .stock-balance, .stock-empty, .file-empty {{
            padding: 14px;
            border: 1px solid alpha(@theme_fg_color, 0.16);
            border-radius: 12px;
            background-color: mix(@theme_base_color, {color}, 0.06);
        }}
        .stock-badge {{
            border-radius: 12px;
            padding: 3px 8px;
            background-color: alpha(@warning_color, 0.18);
        }}
        .stock-balance {{ padding: 6px 12px; }}
        .file-list {{
            border: 1px solid alpha(@theme_fg_color, 0.15);
            border-radius: 12px;
        }}
        .photo-grid > flowboxchild {{ padding: 0; }}
        .plant-metrics > flowboxchild {{ padding: 0; min-width: 180px; }}
        .plant-summary .dim-label {{ opacity: 0.9; }}
        .journal-marker {{
            padding: 8px;
            border-radius: 50%;
            background-color: alpha({color}, 0.16);
        }}
        .photo-tile {{
            padding: 0;
            border: 1px solid alpha(@theme_fg_color, 0.16);
            border-radius: 12px;
            background-image: none;
            background-color: @theme_base_color;
        }}
        .photo-tile:hover {{ border-color: {color}; background-color: mix(@theme_base_color, {color}, 0.06); }}
        .photo-frame {{ background-color: mix(@theme_base_color, {color}, 0.08); }}
        .photo-enlarge {{
            color: white;
            background-color: rgba(15, 23, 18, 0.74);
            border-radius: 50%;
            padding: 6px;
            margin: 8px;
        }}
        .file-type {{
            padding: 3px 7px;
            border-radius: 7px;
            background-color: alpha({color}, 0.15);
        }}
        .stock-quantity, .stock-balance {{
            font-size: 1.15em;
            font-weight: bold;
            font-feature-settings: "tnum";
        }}
        .card-cover {{
            border-radius: 9px;
            color: alpha(@theme_fg_color, 0.55);
            background-color: mix(@theme_base_color, {color}, 0.12);
        }}
        .stage-summary, .location-header {{
            padding: 8px 10px;
            border-radius: 8px;
            background-color: alpha({color}, 0.12);
        }}
        .plant-card {{
            border: 1px solid alpha(@theme_fg_color, 0.17);
            border-radius: 12px;
            background-color: mix(@theme_base_color, {color}, 0.05);
        }}
        .plant-card:hover {{ border-color: {color}; }}
        .plant-card:selected {{ background-color: {color}; color: {foreground}; }}
    """
    owner.palette_css.load_from_data(css.encode())


def restore_palette(owner):
    owner.palette, owner.custom_colors = load_palette(owner.engine.directory / "palette", PALETTE_CHOICES)
    owner.palette_css = Gtk.CssProvider()
    Gtk.StyleContext.add_provider_for_display(
        owner.get_display(), owner.palette_css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION
    )
    settings = Gtk.Settings.get_default()
    owner.palette_handlers = [
        settings.connect("notify::" + key, lambda *_: apply_palette(owner))
        for key in ("gtk-application-prefer-dark-theme", "gtk-theme-name")
    ]
    apply_palette(owner)


def installed_version(fallback):
    try:
        return (Path(__file__).resolve().parents[1] / "VERSION").read_text(encoding="utf-8").strip() or fallback
    except (OSError, UnicodeError):
        return fallback


class AboutWindow(Gtk.Window):
    def __init__(self, owner):
        labels = owner.labels
        self.owner = owner
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=410, title=labels["aboutNative"])
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=20,
                      margin_end=20, margin_top=16, margin_bottom=16)
        self.set_child(Gtk.ScrolledWindow(child=box, hscrollbar_policy=Gtk.PolicyType.NEVER,
                                          max_content_height=560, propagate_natural_height=True))
        box.append(Gtk.Label(label="Canabicultarr", xalign=0, css_classes=["title-2"]))
        self.version = installed_version("")
        version = self.version or labels["nativePreview"]
        box.append(Gtk.Label(label=f'{labels["nativeVersion"]} · {version}', xalign=0, selectable=True, wrap=True))
        box.append(Gtk.Label(label=labels["nativeComponents"], xalign=0, css_classes=["heading"]))
        box.append(Gtk.Label(label="GTK 4 · Kotlin Multiplatform · SQLDelight · SQLite",
                            xalign=0, selectable=True, wrap=True, max_width_chars=36))
        box.append(Gtk.Label(label=labels["nativeUpdateHint"], xalign=0, wrap=True, max_width_chars=36))
        self.check = Gtk.Button(label=labels["nativeCheckUpdate"], halign=Gtk.Align.START,
                                css_classes=["suggested-action"])
        self.check.connect("clicked", self.check_release)
        box.append(self.check)
        self.update_status = Gtk.Label(visible=False, wrap=True, xalign=0, selectable=True)
        box.append(self.update_status)
        self.link = Gtk.LinkButton.new_with_label(RELEASES, labels["nativeReleases"])
        self.link.set_halign(Gtk.Align.START)
        box.append(self.link)
        box.append(Gtk.Separator())
        self.restart = Gtk.Label(label=labels["appLanguageRestart"], xalign=0, wrap=True,
                                 css_classes=["dim-label"])
        self.picker_width = Gtk.SizeGroup(mode=Gtk.SizeGroupMode.HORIZONTAL)
        self.language = self.preference(box, "appLanguage", "language", LANGUAGES,
                                        ("appLanguageSystem", "appLanguageEnglish", "appLanguageFrench"))
        box.append(self.restart)
        self.theme = self.preference(box, "appearance", "appearance", THEMES,
                                     ("themeSystem", "themeLight", "themeDark"))
        self.palette = self.preference(box, "appPalette", "palette", PALETTE_CHOICES,
                                       ("paletteBotanical", "paletteOcean", "paletteTerracotta", "paletteSlate",
                                        "paletteCustom"))
        self.edit_palette = Gtk.Button(label=labels["paletteEdit"], halign=Gtk.Align.END)
        self.edit_palette.connect("clicked", lambda _: PaletteWindow(self).present())
        box.append(self.edit_palette)
        self.error = Gtk.Label(label=labels["modeWriteError"], visible=False, wrap=True, css_classes=["error"])
        box.append(self.error)
        close = Gtk.Button(label=labels["close"], halign=Gtk.Align.END)
        close.connect("clicked", lambda _: self.close())
        box.append(close)
        self.set_focus(close)

    def use_custom_palette(self, colors):
        save_palette(self.owner, "custom", colors)
        index = PALETTE_CHOICES.index("custom")
        if self.palette.get_selected() == index:
            apply_palette(self.owner)
        else:
            self.palette.set_selected(index)
        self.error.set_visible(False)

    def check_release(self, button):
        if not button.get_sensitive():
            return
        button.set_sensitive(False)
        button.set_label(self.owner.labels["nativeCheckingUpdate"])
        self.update_status.set_visible(False)

        def lookup():
            try:
                result = self.owner.engine.check_update(self.version)
            except (OSError, ValueError):
                result = None
            GLib.idle_add(self.show_release, result)

        Thread(target=lookup, daemon=True).start()

    def show_release(self, result):
        if not self.get_visible():
            return GLib.SOURCE_REMOVE
        labels = self.owner.labels
        self.check.set_label(labels["nativeCheckUpdate"])
        self.check.set_sensitive(True)
        message = labels["serverAboutUnavailable"]
        if isinstance(result, dict):
            message = labels.get(result.get("status"), message)
            if result.get("latest"):
                message += f' · {labels["serverAboutLatest"]} {result["latest"]}'
        self.update_status.set_label(message)
        self.update_status.set_visible(True)
        return GLib.SOURCE_REMOVE

    def preference(self, box, title, name, choices, keys):
        labels = self.owner.labels
        picker = Gtk.DropDown.new_from_strings([labels[key] for key in keys])
        path = self.owner.engine.directory / name
        current = self.owner.palette if name == "palette" else load_choice(path, choices)
        self.picker_width.add_widget(picker)
        picker.set_selected(choices.index(current))
        picker.update_property([Gtk.AccessibleProperty.LABEL], [labels[title]])
        line = Gtk.Box(spacing=8)
        line.append(Gtk.Label(label=labels[title], xalign=0, hexpand=True, wrap=True))
        line.append(picker)
        box.append(line)
        if name == "language":
            self.restart.set_visible(language(current) != self.owner.language)

        def change(control, _):
            nonlocal current
            index = control.get_selected()
            if index >= len(choices) or choices[index] == current:
                return
            selected = choices[index]
            try:
                if name == "palette":
                    if selected != self.owner.palette:
                        save_palette(self.owner, selected, self.owner.custom_colors)
                elif index == 0:
                    path.unlink(missing_ok=True)
                else:
                    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                    GLib.file_set_contents(str(path), selected.encode())
            except (OSError, GLib.Error):
                control.set_selected(choices.index(current))
                self.error.set_visible(True)
                return
            self.error.set_visible(False)
            current = selected
            if name == "language":
                self.restart.set_visible(language(selected) != self.owner.language)
                return
            if name == "appearance":
                self.owner.theme = selected
                apply_theme(selected)
            else:
                apply_palette(self.owner)

        picker.connect("notify::selected", change)
        return picker

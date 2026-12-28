"""Image-only views of the standalone library and attached galleries."""

from gi.repository import Gtk, Pango

from cards import card_time, icon, short_label
from display_locale import display_date
from file_explorer import FileExplorer, file_size
from image_tools import PhotoPreview, texture


class PhotoSize(Gtk.Widget):
    """Measure the frame independently of each image's dimensions or orientation."""

    def do_get_request_mode(self):
        return Gtk.SizeRequestMode.HEIGHT_FOR_WIDTH

    def do_measure(self, orientation, for_size):
        if orientation == Gtk.Orientation.HORIZONTAL:
            return 160, 176, -1, -1
        height = round((for_size if for_size >= 0 else 160) * 0.75)
        return height, height, -1, -1


class PhotoGrid(Gtk.FlowBox):
    def __init__(self, owner):
        super().__init__(homogeneous=True, column_spacing=12, row_spacing=12,
                         min_children_per_line=1, max_children_per_line=10, valign=Gtk.Align.START,
                         selection_mode=Gtk.SelectionMode.NONE, css_classes=["photo-grid"])
        self.owner = owner
        self.labels = owner.labels
        self.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["photoLibrary"]])

    def clear(self):
        while tile := self.get_child_at_index(0):
            self.remove(tile)

    def preview(self, item):
        owner = self.owner
        if owner.pending or owner.closed or not item.get("path"):
            return
        link = None
        link_label = "linkPhoto"
        if owner.library_page is not None and owner.photo_target:
            link = lambda: owner.run(1, link=item["id"])
            if owner.gallery:
                link_label = "linkLocationPhoto" if owner.gallery.location else "linkStrainPhoto"
        PhotoPreview(owner, FileExplorer.file_label(item), item["path"], link, link_label).present()

    def add_photo(self, item):
        tile = Gtk.FlowBoxChild(focusable=False)
        # Keep the texture, not a second copy of the decoded thumbnail in the row.
        tile.record = {key: value for key, value in item.items() if key != "preview"}
        name = FileExplorer.file_label(item)
        title = item.get("title") or item["name"]
        label = self.labels["filePreview"] + " · " + name
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        tile.zoom = Gtk.Button(child=body, tooltip_text=label, css_classes=["photo-tile"],
                               overflow=Gtk.Overflow.HIDDEN)
        tile.zoom.update_property([Gtk.AccessibleProperty.LABEL], [label])
        tile.frame = Gtk.Overlay(child=PhotoSize(), css_classes=["photo-frame"])
        body.append(tile.frame)
        if frame := item.get("preview"):
            picture = Gtk.Picture(paintable=texture(frame), can_shrink=True, alternative_text=title)
            if hasattr(Gtk, "ContentFit"):
                picture.set_content_fit(Gtk.ContentFit.CONTAIN)
            tile.frame.add_overlay(picture)
            expand = icon("expand")
            expand.set_halign(Gtk.Align.END)
            expand.set_valign(Gtk.Align.START)
            expand.add_css_class("photo-enlarge")
            tile.frame.add_overlay(expand)
            tile.zoom.connect("clicked", lambda _, record=tile.record: self.preview(record))
        else:
            missing = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, valign=Gtk.Align.CENTER)
            missing.append(icon("image", 26))
            missing.append(Gtk.Label(label=self.labels["missingFile"], justify=Gtk.Justification.CENTER,
                                     wrap=True, css_classes=["caption"], margin_start=8, margin_end=8))
            tile.frame.add_overlay(missing)
            tile.zoom.set_sensitive(False)
            tile.zoom.set_tooltip_text(self.labels["missingFile"] + " · " + name)
        caption = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, margin_start=12, margin_end=48,
                          margin_top=10, margin_bottom=10)
        heading = short_label(title, "heading")
        heading.set_ellipsize(Pango.EllipsizeMode.MIDDLE)
        heading.set_max_width_chars(17)
        heading.set_tooltip_text(name)
        caption.append(heading)
        facts = [item["mimeType"].split("/")[-1].upper(), file_size(self.labels, item["byteCount"])]
        if date := card_time(item["createdAt"]):
            facts.insert(0, display_date(date))
        detail = short_label(" · ".join(facts), "caption", "dim-label")
        detail.set_max_width_chars(20)
        caption.append(detail)
        body.append(caption)
        panel = Gtk.Overlay(child=tile.zoom)
        button = Gtk.Button(child=icon("download"), halign=Gtk.Align.END, valign=Gtk.Align.END,
                            margin_end=8, margin_bottom=10, css_classes=["flat"], sensitive=bool(item.get("path")))
        hint = self.labels["export"] + " · " + name
        button.set_tooltip_text(hint + "\n" + self.labels["exportHint"])
        button.update_property([Gtk.AccessibleProperty.LABEL], [hint])
        button.connect("clicked", lambda _, target=item["id"]: self.owner.run(self.owner.page, export=target))
        tile.export = button
        panel.add_overlay(button)
        tile.set_child(panel)
        self.insert(tile, -1)

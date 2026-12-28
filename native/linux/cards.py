"""Shared visual elements for local and connected GTK cards."""

from datetime import datetime
from functools import lru_cache
import json
from pathlib import Path

from gi.repository import Gdk, GdkPixbuf, Gtk, Pango

from display_locale import display_date, display_number
from image_tools import texture


ICONS = json.loads((Path(__file__).resolve().parents[1] / "icons/web.json").read_text(encoding="utf-8"))


@lru_cache(maxsize=64)
def icon_mask(name, size):
    loader = GdkPixbuf.PixbufLoader.new_with_type("svg")
    loader.set_size(size, size)
    loader.write(ICONS[name].encode())
    loader.close()
    return loader.get_pixbuf()


def draw_icon(widget, context, width, height, name):
    # Tint the shared monochrome SVG with the current GTK state and theme.
    size = min(width, height)
    scale = widget.get_scale_factor()
    context.translate((width - size) / 2, (height - size) / 2)
    context.scale(1 / scale, 1 / scale)
    Gdk.cairo_set_source_pixbuf(context, icon_mask(name, size * scale), 0, 0)
    mask = context.get_source()
    Gdk.cairo_set_source_rgba(context, widget.get_style_context().get_color())
    context.mask(mask)


def icon(name, size=16):
    area = Gtk.DrawingArea(content_width=size, content_height=size, valign=Gtk.Align.CENTER,
                           halign=Gtk.Align.CENTER, can_target=False)
    area.set_draw_func(draw_icon, name)
    return area


def cover(frame, compact=False):
    height = 72 if compact else 178
    area = Gtk.Overlay(height_request=height, width_request=108 if compact else -1,
                       valign=Gtk.Align.CENTER, overflow=Gtk.Overflow.HIDDEN,
                       css_classes=["card-cover"], can_target=False)
    if frame:
        photo = Gtk.Picture(paintable=texture(frame), can_shrink=True)
        if hasattr(Gtk, "ContentFit"):
            photo.set_content_fit(Gtk.ContentFit.COVER if frame[1] >= frame[2] else Gtk.ContentFit.CONTAIN)
        area.add_overlay(photo)
    else:
        area.add_overlay(icon("leaf", height // 3))
    return area


def short_label(value, *styles):
    return Gtk.Label(label=value, xalign=0, tooltip_text=value, ellipsize=Pango.EllipsizeMode.END,
                     hexpand=True, css_classes=list(styles))


def caption(symbol, value, warning=False):
    line = Gtk.Box(spacing=6)
    line.append(icon(symbol, 14))
    line.append(short_label(value, "caption"))
    line.add_css_class("warning" if warning else "dim-label")
    return line


def card_heading(title, reference, suffix=""):
    line = Gtk.Box(spacing=8)
    code = "#" + reference[:8]
    line.append(short_label(title.removesuffix(" · " + code), "heading"))
    line.append(Gtk.Label(label=code + suffix, css_classes=["dim-label", "caption"]))
    return line


def strain_summary(detail, labels, fields):
    values = []
    for key in ("thc", "cbd"):
        if value := fields.get(key):
            values.append(f"{labels[key]} {value}")
    if value := fields.get("yield") or fields.get("theoreticalYield"):
        values.append(f'{labels["theoreticalYield"]} {display_number(value)}')
    if values:
        detail.append(caption("chart", " · ".join(values)))
    if fields.get("seedStock") is not None:
        detail.append(caption("inventory", f'{labels["stockForStrain"]} · {display_number(fields["seedStock"])}'))


def card_time(stamp):
    try:
        return datetime.fromtimestamp(stamp / 1000) if stamp is not None else None
    except (ValueError, OverflowError, OSError):
        # A server timestamp can be outside the range of the local calendar.
        return None


def journal_rows(items, labels):
    previous_day = None
    for item in items:
        stamp = card_time(item["occurredAt"])
        day = stamp.date() if stamp else None
        row = Gtk.ListBoxRow()
        row.record = item
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_top=8, margin_bottom=8,
                      margin_start=6, margin_end=6)
        if day and day != previous_day:
            box.append(Gtk.Label(label=display_date(stamp), xalign=0, css_classes=["heading"],
                                 accessible_role=Gtk.AccessibleRole.HEADING))
        previous_day = day
        title = labels.get(item.get("journalTitleKey"), labels["plantEvent_commented"])
        line = Gtk.Box(spacing=10)
        marker = icon(item.get("journalIcon") if item.get("journalIcon") in ICONS else "journal", 17)
        marker.set_valign(Gtk.Align.START)
        marker.add_css_class("journal-marker")
        line.append(marker)
        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True)
        heading = Gtk.Box(spacing=8)
        heading.append(short_label(title, "heading"))
        description = [title]
        if item.get("corrected"):
            corrected = labels["serverHistoryCorrected"]
            heading.append(Gtk.Label(label=corrected, css_classes=["file-type", "caption"]))
            description.append(corrected)
        count = item.get("attachmentCount", int(bool(item.get("documentId"))))
        if count:
            files = f'{labels["filesTab"]} · {count}'
            heading.append(icon("file", 14))
            heading.append(Gtk.Label(label=str(count), tooltip_text=files, css_classes=["caption"]))
            description.append(files)
        if stamp:
            description.append(display_date(stamp, "%x %X"))
            heading.append(Gtk.Label(label=display_date(stamp, "%H:%M"), tooltip_text=description[-1],
                                     css_classes=["caption"]))
        body.append(heading)
        text = item["journalText"] if item.get("journalText") is not None else item.get("note")
        if text:
            # Pango limits lines per paragraph. Keep the preview bounded for multiline notes too.
            note = short_label(" · ".join(filter(None, text.splitlines())))
            note.set_tooltip_text(text)
            note.set_wrap(True)
            note.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
            note.set_lines(3)
            note.set_selectable(True)
            body.append(note)
            description.append(text)
        line.append(body)
        if item.get("documentId"):
            tile = Gtk.Overlay(width_request=52, height_request=52, valign=Gtk.Align.CENTER,
                               overflow=Gtk.Overflow.HIDDEN, css_classes=["card-cover"])
            if frame := item.get("preview"):
                image = Gtk.Picture(paintable=texture(frame), can_shrink=True, alternative_text=labels["photo"])
                if hasattr(Gtk, "ContentFit"):
                    image.set_content_fit(Gtk.ContentFit.COVER)
                tile.add_overlay(image)
            else:
                tile.add_overlay(icon("image"))
                tile.set_tooltip_text(labels["missingFile"])
                description.append(labels["missingFile"])
            line.append(tile)
        line.append(Gtk.Image(icon_name="go-next-symbolic"))
        box.append(line)
        row.set_child(box)
        row.update_property([Gtk.AccessibleProperty.LABEL], [" · ".join(description)])
        yield row


def stage_timing(labels, since, due, day=None):
    now = datetime.now()
    start, end = map(card_time, (since, due))
    if day is None and start and start <= now:
        day = (now.date() - start.date()).days + 1
    # Round elapsed time to whole days like the web and mobile cards, including DST changes.
    duration = (due - since + 43_200_000) // 86_400_000 if start and end and due > since else 0
    if not day or day <= 0:
        return "", None
    pattern = labels["connectedStageAge" if duration else "connectedStageDay"]
    age = pattern.format(week=(day - 1) // 7 + 1, day=day)
    return (f"{age} / {duration}", min(1, day / duration)) if duration else (age, None)


def stage_summary(detail, labels, title, *, symbol=None, since=None, due=None, day=None, watered=None, watering_due=False):
    start, end, last = map(card_time, (since, due, watered))
    age, fraction = stage_timing(labels, since, due, day)
    stage = Gtk.Box(spacing=6, css_classes=["stage-summary"])
    if symbol:
        stage.append(icon(symbol))
    stage.append(short_label(f"{title} · {display_date(start)}" if start else title, "heading"))
    if age:
        stage.append(Gtk.Label(label=age, css_classes=["caption"]))
    detail.append(stage)
    if fraction is not None:
        progress = Gtk.ProgressBar(fraction=fraction)
        progress.update_property([Gtk.AccessibleProperty.LABEL], [title])
        detail.append(progress)
    if end:
        late = end < datetime.now()
        status = labels["overdue" if late else "stageDue"]
        detail.append(caption("calendar", f'{status} · {display_date(end, "%x %H:%M")}', late))
    if last:
        detail.append(caption("water", f'{labels["connectedLastWatering"]} · {display_date(last, "%x %H:%M")}'))
    if watering_due:
        detail.append(caption("water", labels["connectedWatering"], True))

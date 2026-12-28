"""Print the paginated site overview to an in-memory A4 PDF, without opening a browser."""

import io
from datetime import date, datetime

import cairo
import gi

gi.require_version("PangoCairo", "1.0")
from gi.repository import Pango, PangoCairo

from display_locale import language

INK = (0.09, 0.27, 0.22)
MUTED = (0.27, 0.37, 0.34)
GREEN = (0.15, 0.52, 0.36)
ACTIVITY = ((0.16, 0.43, 0.74), GREEN, (0.85, 0.48, 0.12))
LEGEND = ("activityWaterings", "maintenance", "activityTransitions")


class OverviewPage:
    def __init__(self, surface, labels):
        self.labels = labels
        self.french = language() == "fr"
        self.ctx = cairo.Context(surface)
        self.layout = PangoCairo.create_layout(self.ctx)
        self.layout.set_ellipsize(Pango.EllipsizeMode.END)
        self.layout.set_single_paragraph_mode(True)

    def rect(self, x, y, width, height, color):
        self.ctx.set_source_rgb(*color)
        self.ctx.rectangle(x, y, width, height)
        self.ctx.fill()

    def text(self, value, x, y, width, size=10, *, bold=False, right=False, color=INK):
        font = Pango.FontDescription.from_string("Sans Bold" if bold else "Sans")
        font.set_absolute_size(size * Pango.SCALE)
        self.layout.set_font_description(font)
        self.layout.set_text(value, -1)
        self.layout.set_width(width * Pango.SCALE)
        self.layout.set_alignment(Pango.Alignment.RIGHT if right else Pango.Alignment.LEFT)
        height = self.layout.get_size()[1] / Pango.SCALE
        self.ctx.move_to(x, y - height / 2)
        self.ctx.set_source_rgb(*color)
        PangoCairo.show_layout(self.ctx, self.layout)

    def line(self, line, y):
        kind = line["kind"]
        if kind == "legend":
            for i, key in enumerate(LEGEND):
                x = 42 + i * 173
                self.rect(x, y - 4, 8, 8, ACTIVITY[i])
                self.text(self.labels[key], x + 13, y, 150, 9)
            return
        label = self.labels[line["label"]] if line["label"] else ""
        parts = (line["name"], label) if kind == "reading" else (label, line["name"])
        title = " · ".join(part for part in parts if part)
        if kind == "trend":
            self.text(title, 42, y, 143)
            points = line["bars"]
            self.ctx.set_source_rgb(*GREEN)
            self.ctx.set_line_width(1.5)
            for i, point in enumerate(points):
                self.ctx.line_to(193 + i * 360 / (len(points) - 1), y + 10 - point / 50)
            self.ctx.stroke()
            return
        if kind == "heading":
            self.rect(34, y - 12, 527, 24, (0.90, 0.96, 0.92))
            self.text(title, 42, y, 511, 11, bold=True)
            return
        if kind == "day":
            title = date.fromisoformat(title).strftime("%d/%m/%Y" if self.french else "%m/%d/%Y")
        if line["bars"]:
            self.text(title, 42, y, 213)
            left = 267
            self.rect(left, y - 4, 156, 8, (0.92, 0.94, 0.93))
            for i, segment in enumerate(line["bars"]):
                width = segment * 156 / 1000
                self.rect(left, y - 4, width, 8, ACTIVITY[i] if kind == "day" else GREEN)
                left += width
        else:
            self.text(title, 42, y, 380)
        value = line["value"].replace(".", ",") if self.french else line["value"]
        self.text(value, 433, y, 120, bold=True, right=True)

    def draw(self, report, number, lines):
        stamp = datetime.fromtimestamp(report["createdAt"] / 1000)
        self.rect(0, 0, 595, 842, (1, 1, 1))
        self.text("Canabicultarr", 34, 33, 250, 11, bold=True, color=GREEN)
        self.text(stamp.strftime("%d/%m/%Y %H:%M" if self.french else "%m/%d/%Y %I:%M %p"),
                  295, 33, 266, right=True, color=MUTED)
        self.text(self.labels[report["title"]], 34, 61, 527, 19, bold=True)
        self.text(report["site"], 34, 87, 527, 12, color=MUTED)
        for i, line in enumerate(lines):
            self.line(line, 124 + i * 28)
        self.rect(34, 782, 527, 1, (0.83, 0.88, 0.85))
        self.text("Canabicultarr", 34, 803, 290, 9, color=MUTED)
        self.text(f'{number} / {len(report["pages"])}', 435, 803, 126, 9, right=True, color=MUTED)
        self.ctx.show_page()


def render_pdf(report, labels, cancelled):
    output = io.BytesIO()
    with cairo.PDFSurface(output, 595, 842) as surface:
        surface.set_metadata(cairo.PDF_METADATA_TITLE, labels[report["title"]] + " · " + report["site"])
        page = OverviewPage(surface, labels)
        for number, lines in enumerate(report["pages"], 1):
            if cancelled.is_set():
                raise InterruptedError()
            page.draw(report, number, lines)
    return output.getvalue()

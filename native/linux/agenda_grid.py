"""Week and month navigation shared by local and connected calendars."""

import calendar
from datetime import date, datetime, time, timedelta

from gi.repository import Gtk

from display_locale import display_date, weekday


def local_millis(moment):
    # A naive datetime uses the device zone, including the offset on the requested day.
    return round(moment.timestamp() * 1000)


class AgendaGrid(Gtk.Box):
    def __init__(self, owner, on_mode):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=6)
        self.owner = owner
        self.labels = owner.labels
        self.anchor = date.today()
        self.buttons = {}
        self.mode = Gtk.DropDown.new_from_strings([self.labels["week"], self.labels["month"]])
        self.mode.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["calendarView"]])
        self.mode.connect("notify::selected", lambda *_: on_mode())
        controls = Gtk.Box(spacing=6)
        controls.append(self.mode)
        today = Gtk.Button(label=self.labels["today"])
        today.connect("clicked", lambda _: owner.choose_day(date.today()))
        controls.append(today)
        for key, icon, direction in (("previousPeriod", "go-previous-symbolic", -1),
                                     ("nextPeriod", "go-next-symbolic", 1)):
            button = Gtk.Button(icon_name=icon, tooltip_text=self.labels[key])
            button.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[key]])
            button.connect("clicked", self.navigate, direction)
            controls.append(button)
        self.append(controls)
        self.heading = Gtk.Label(css_classes=["heading"])
        self.append(self.heading)
        self.rows = Gtk.Grid(column_homogeneous=True, column_spacing=3, row_spacing=3)
        self.append(self.rows)

    def navigate(self, _, direction):
        if self.mode.get_selected():
            first = self.anchor.replace(day=1)
            offset = -1 if direction < 0 else calendar.monthrange(first.year, first.month)[1]
            target = (first + timedelta(days=offset)).replace(day=1)
        else:
            target = self.anchor + timedelta(days=direction * 7)
        if 1970 <= target.year <= 9998:
            self.anchor = target
            self.owner.clear_filter()

    def boundaries(self):
        day = self.anchor
        if self.mode.get_selected():
            weeks = calendar.Calendar().monthdatescalendar(day.year, day.month)
            self.days = [d for week in weeks for d in week]
            month = self.labels["calendarMonthNames"].split()[day.month - 1]
            self.heading.set_text(f"{month} {day.year}")
        else:
            first = day - timedelta(days=day.weekday())
            self.days = [first + timedelta(days=i) for i in range(7)]
            self.heading.set_text(display_date(first) + " – " + display_date(self.days[-1]))
        return [local_millis(datetime.combine(d, time.min)) for d in self.days + [self.days[-1] + timedelta(days=1)]]

    def clear(self):
        while child := self.rows.get_first_child():
            self.rows.remove(child)
        self.buttons.clear()

    def render(self, counts, count_key):
        self.clear()
        count_label = self.labels[count_key]
        for col, day in enumerate(self.days[:7]):
            self.rows.attach(Gtk.Label(label=weekday(day, self.labels), css_classes=["dim-label"]), col, 0, 1, 1)
        for index, (day, count) in enumerate(zip(self.days, counts)):
            hint = f'{display_date(day)} · {count_label} · {count}'
            button = Gtk.ToggleButton(active=day == self.owner.day, tooltip_text=hint, css_classes=["flat"])
            button.update_property([Gtk.AccessibleProperty.LABEL], [hint])
            button.set_sensitive(1970 <= day.year <= 9998)
            button.set_child(Gtk.Label(label=f'{day.day}\n{count or "·"}', justify=Gtk.Justification.CENTER))
            if day == date.today():
                button.add_css_class("suggested-action")
            elif self.mode.get_selected() and day.month != self.anchor.month:
                button.add_css_class("dim-label")
            button.connect("clicked", self.select, day)
            self.rows.attach(button, index % 7, index // 7 + 1, 1, 1)
            self.buttons[day] = button

    def select(self, button, day):
        if self.owner.day == day:
            self.owner.clear_filter()
        else:
            self.owner.choose_day(day)

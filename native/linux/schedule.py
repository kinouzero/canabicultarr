"""Local plant stages, reminders and activity calendar."""

import json
import threading
from datetime import date, datetime, time, timedelta
from pathlib import Path

from gi.repository import GLib, Gtk

from agenda_grid import AgendaGrid, local_millis
from appearance import with_icon
from display_locale import display_date, display_number
from connection import column, text, timestamp
from workspace import WorkspaceWindow

STAGES = json.loads((Path(__file__).resolve().parents[1] / "strings" / "stages.json").read_text(encoding="utf-8"))


def days_late(due_at, now):
    if due_at > now:
        return None
    return (datetime.fromtimestamp(now / 1000).date() - datetime.fromtimestamp(due_at / 1000).date()).days


def reminder_details(labels, due_at, stage, stage_name=None):
    source = labels["manualReminder"] if not stage else labels["cycleReminder"] + " · " + (stage_name or labels.get(stage, stage))
    days = days_late(due_at, local_millis(datetime.now()))
    details = timestamp(due_at) + " · " + source
    if days is None:
        return details, False
    late = labels["daysLate"].replace("{days}", str(days)) if days > 0 else labels["overdue"]
    return late + " · " + details, True


def reminder_time(day, hour, minute):
    moment = datetime.combine(day, time(hour, minute))
    if moment.timestamp() != moment.replace(fold=1).timestamp() or datetime.fromtimestamp(moment.timestamp()) != moment:
        raise ValueError("Invalid or ambiguous local time")
    return local_millis(moment)


def suggested_time(now):
    candidate = int(now.timestamp()) // 60 * 60 + 3600
    while True:
        local = datetime.fromtimestamp(candidate)
        if local.replace(fold=0).timestamp() == local.replace(fold=1).timestamp():
            return candidate
        candidate += 60


def stage_deadline(duration, today=None):
    if not duration:
        return None
    if not duration.isascii() or not duration.isdecimal() or len(duration) > 4 or int(duration) == 0:
        raise ValueError("Invalid stage duration")
    return reminder_time((today or date.today()) + timedelta(days=int(duration)), 12, 0)


class DayPicker(Gtk.MenuButton):
    def __init__(self, initial=None, changed=None):
        self.calendar = Gtk.Calendar()
        if initial:
            self.calendar.select_day(initial)
        super().__init__(label=display_date(self.calendar.get_date()), popover=Gtk.Popover(child=self.calendar))
        self.changed = changed
        self.calendar.connect("day-selected", self.choose_day)

    def selected_date(self):
        day = self.calendar.get_date()
        return date(day.get_year(), day.get_month(), day.get_day_of_month())

    def choose_day(self, *_):
        self.popdown()
        self.set_label(display_date(self.calendar.get_date()))
        if self.changed:
            self.changed(self.selected_date())


class ReminderFields(Gtk.Box):
    def __init__(self, labels, submit, record=None):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        seconds = record["dueAt"] // 1000 if record else suggested_time(datetime.now())
        default = GLib.DateTime.new_from_unix_local(seconds)
        self.name = Gtk.Entry(placeholder_text=labels["reminderName"], text=record["label"] if record else "")
        self.name.update_property([Gtk.AccessibleProperty.LABEL], [labels["reminderName"]])
        self.name.connect("activate", submit)
        self.append(self.name)
        self.day = DayPicker(default)
        row = Gtk.Box(spacing=8)
        row.append(text(labels["dueDate"]))
        row.append(self.day)
        self.append(row)
        clock = Gtk.Box(spacing=8)
        clock.append(text(labels["dueTime"]))
        self.hour = Gtk.SpinButton.new_with_range(0, 23, 1)
        self.minute = Gtk.SpinButton.new_with_range(0, 59, 1)
        for spin, value in ((self.hour, default.get_hour()), (self.minute, default.get_minute())):
            spin.set_value(value)
            spin.set_numeric(True)
            spin.update_property([Gtk.AccessibleProperty.LABEL], [labels["dueTime"]])
            if spin == self.minute:
                clock.append(text(":"))
            clock.append(spin)
        self.append(clock)

    def due(self):
        return reminder_time(self.day.selected_date(), self.hour.get_value_as_int(), self.minute.get_value_as_int())


class StageFields(Gtk.Box):
    def __init__(self, labels, options=None):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.labels = labels
        self.keys = []
        self.stage = Gtk.DropDown(enable_search=True)
        self.set_options(options)
        self.stage.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["chooseStage"]])
        self.append(self.stage)
        self.duration = Gtk.Entry(placeholder_text=self.labels["stageDays"], visible=False)
        self.duration.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["stageDays"]])
        self.duration.set_input_purpose(Gtk.InputPurpose.DIGITS)
        self.deadline = text()
        self.append(self.duration)
        self.append(self.deadline)
        self.stage.connect("notify::selected", self.select_stage)
        self.duration.connect("changed", self.preview_deadline)
        self.deadline.set_visible(False)

    def set_options(self, options):
        titles = {o["value"]: o["name"] or self.labels[o["label"]] for o in options or ()}
        if not titles:
            titles = {key: self.labels[key] for key in STAGES}
        icons = {o["value"]: o.get("icon") for o in options or ()}
        if self.keys == list(titles) and self.titles == titles and self.icons == icons:
            return
        selected = self.stage.get_selected()
        previous = self.keys[selected - 1] if 1 <= selected <= len(self.keys) else None
        self.keys = list(titles)
        self.titles = titles
        self.icons = icons
        choices = [with_icon(icons.get(key), title) for key, title in titles.items()]
        self.stage.set_model(Gtk.StringList.new([self.labels["chooseStage"], *choices]))
        self.stage.set_selected(self.keys.index(previous) + 1 if previous in titles else 0)

    def select_stage(self, *_):
        index = self.stage.get_selected()
        self.duration.set_text("")
        self.duration.set_visible(1 <= index <= len(self.keys) and self.keys[index - 1] != "archived")

    def preview_deadline(self, *_):
        try:
            due = stage_deadline(self.duration.get_text().strip())
            message = self.labels["stageDue"] + " · " + timestamp(due) if due else ""
        except ValueError:
            message = self.labels["invalidStageDays"]
        self.deadline.set_text(message)
        self.deadline.set_visible(bool(message))

    def values(self):
        index = self.stage.get_selected()
        if not 1 <= index <= len(self.keys):
            raise ValueError(self.labels["chooseStage"])
        stage = self.keys[index - 1]
        try:
            due = stage_deadline(self.duration.get_text().strip())
        except ValueError:
            raise ValueError(self.labels["invalidStageDays"]) from None
        return stage, due, self.labels["stageDue"] + " · " + self.titles[stage] if due else None


class ScheduleWindow(Gtk.Window):
    def __init__(self, owner, view, plant, site=None):
        self.labels = owner.labels
        self.site_id = site[1] if site else None
        title = self.labels["agendaSite" if site else view]
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=490, default_height=690 if view == "agenda" else 510, title=title)
        self.worker = owner.worker
        self.engine = owner.engine
        self.alerts = owner.alerts
        self.view = view
        self.owner = owner
        self.refresh_parent = False
        self.plant_id = plant[1] if plant else None
        self.page = 1
        self.pending = None
        self.closed = False
        self.editor = None
        self.connect("close-request", self.close_panel)
        self.panel = column()
        self.panel.set_margin_start(20)
        self.panel.set_margin_end(20)
        self.panel.set_margin_top(20)
        self.panel.set_margin_bottom(20)
        self.set_child(self.panel)
        if plant:
            self.panel.append(text(plant[0]))
        if view == "cycle":
            self.current = None
            self.stage_fields = StageFields(self.labels)
            self.panel.append(self.stage_fields)
            prompt = self.labels["harvestWeightGrams"]
            self.weight = Gtk.Entry(placeholder_text=prompt, input_purpose=Gtk.InputPurpose.NUMBER, visible=False)
            self.weight.update_property([Gtk.AccessibleProperty.LABEL, Gtk.AccessibleProperty.REQUIRED], [prompt, True])
            self.panel.append(self.weight)
            self.stage_fields.stage.connect("notify::selected", self.show_weight)
            actions = Gtk.Box(spacing=8, homogeneous=True)
            self.stage_actions = self.button("stageActions", self.open_stage_actions)
            actions.append(self.stage_actions)
            actions.append(self.button("recordStage", self.change_stage))
            self.panel.append(actions)
        else:
            if not plant:
                self.scope = text(site[0] if site else self.labels["agendaAllSites"])
                self.scope.add_css_class("heading")
                self.panel.append(self.scope)
                modes = Gtk.Box(homogeneous=True, css_classes=["linked"])
                self.planned = Gtk.ToggleButton(label=self.labels["agendaPlanned"], active=True)
                self.history = Gtk.ToggleButton(label=self.labels["agendaHistory"])
                self.history.set_group(self.planned)
                for mode in (self.planned, self.history):
                    modes.append(mode)
                    mode.connect("toggled", self.switch_mode)
                self.panel.append(modes)
                self.alert_controls = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
                self.alert_controls.set_visible(not self.site_id)
                self.panel.append(self.alert_controls)
                self.alert_toggle = Gtk.Switch(active=self.alerts.enabled, valign=Gtk.Align.CENTER)
                self.alert_toggle.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["localAlerts"]])
                self.alert_toggle.connect("notify::active", self.toggle_alerts)
                row = Gtk.Box(spacing=8)
                row.append(self.alert_toggle)
                row.append(text(self.labels["localAlerts"]))
                self.alert_controls.append(row)
                self.alerts.hint = text(self.labels[self.alerts.problem or "localAlertsDesktop"])
                self.alerts.hint.add_css_class("dim-label")
                self.alert_controls.append(self.alerts.hint)
                self.day = None
                self.calendar = AgendaGrid(self, lambda: self.load(1))
                self.panel.append(self.calendar)
                self.day_button = DayPicker(changed=self.choose_day)
                self.day_button.set_label(self.labels["allDays"])
                self.clear = self.button("allDays", self.clear_filter)
                self.clear.set_visible(False)
                filters = Gtk.Box(spacing=8)
                filters.append(Gtk.Label(label=self.labels["chooseDay"], xalign=0, hexpand=True))
                filters.append(self.day_button)
                filters.append(self.clear)
                self.panel.append(filters)
            else:
                self.fields = ReminderFields(self.labels, self.create_reminder)
                self.panel.append(self.fields)
                self.panel.append(self.button("addReminder", self.create_reminder))
        self.status = text()
        self.status.set_visible(False)
        self.status.connect("notify::label", lambda label, _: label.set_visible(bool(label.get_text())))
        self.panel.append(self.status)
        self.rows = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"],
                                valign=Gtk.Align.START, show_separators=True)
        self.panel.append(Gtk.ScrolledWindow(child=self.rows, vexpand=True))
        controls = Gtk.Box(spacing=8, homogeneous=True)
        self.previous = self.button("previous", lambda _: self.load(self.page - 1))
        self.next = self.button("next", lambda _: self.load(self.page + 1))
        controls.append(self.previous)
        controls.append(self.button("refresh", lambda _: self.load(self.page)))
        controls.append(self.next)
        self.panel.append(controls)
        self.load(1)

    def button(self, key, callback):
        button = Gtk.Button(label=self.labels[key])
        button.connect("clicked", callback)
        return button

    def toggle_alerts(self, control, *_):
        if control.get_active() != self.alerts.enabled:
            self.alerts.set_enabled(control.get_active())
            control.set_active(self.alerts.enabled)

    def switch_mode(self, mode):
        if not mode.get_active():
            return
        self.alert_controls.set_visible(not self.site_id and mode is self.planned)
        self.page = 1
        self.previous.set_sensitive(False)
        self.next.set_sensitive(False)
        self.calendar.clear()
        while child := self.rows.get_first_child():
            self.rows.remove(child)
        self.load(1)

    def choose_day(self, day):
        if not 1970 <= day.year <= 9998:
            self.clear_filter()
            return
        self.calendar.anchor = day
        self.day_button.set_label(display_date(day))
        self.clear.set_visible(True)
        self.day = day
        self.load(1)

    def show_all_sites(self):
        # A desktop notification may refer to a different site than the open schedule.
        self.site_id = None
        self.set_title(self.labels["agenda"])
        self.scope.set_text(self.labels["agendaAllSites"])
        self.alert_controls.set_visible(True)
        self.clear_filter(show_planned=True)

    def clear_filter(self, *_, show_planned=False):
        self.clear.set_visible(False)
        self.day = None
        self.day_button.set_label(self.labels["allDays"])
        if show_planned and self.history.get_active():
            self.planned.set_active(True)
        else:
            self.load(1)

    def open_stage_actions(self, *_):
        WorkspaceWindow(self, "lifecycle", self.plant_id, on_saved=self.stage_saved).present()

    def stage_saved(self):
        self.refresh_parent = True
        self.stage_fields.stage.set_selected(0)
        self.load(1)

    def show_weight(self, *_):
        index = self.stage_fields.stage.get_selected() - 1
        keys = self.stage_fields.keys
        needed = self.current == "curing" and 0 <= index < len(keys) and keys[index] == "maturation"
        self.weight.set_visible(needed)
        if not needed:
            self.weight.set_text("")

    def change_stage(self, *_):
        try:
            stage, due, label = self.stage_fields.values()
        except ValueError as error:
            self.status.set_text(str(error))
            return
        if stage == self.current:
            self.status.set_text(self.labels["sameStage"])
            return
        request = {"operation": "recordStage", "plantId": self.plant_id, "stage": stage}
        if self.weight.get_visible():
            request["harvestWeightGrams"] = self.weight.get_text().strip()
        if due is not None:
            request.update(dueAt=due, reminderLabel=label)
        self.run(request)

    def create_reminder(self, *_):
        self.save_reminder(self.fields, self.status, {"operation": "addReminder", "plantId": self.plant_id})

    def edit_reminder(self, record):
        if self.editor or self.pending:
            return
        self.editor = Gtk.Window(transient_for=self, modal=True, destroy_with_parent=True,
                                 title=self.labels["editReminder"], default_width=360)
        panel = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12,
                        margin_top=20, margin_bottom=20, margin_start=20, margin_end=20)
        self.editor.set_child(panel)
        self.editor.connect("close-request", self.close_editor)
        self.editor_status = text()

        def submit(*_):
            self.save_reminder(fields, self.editor_status, {"operation": "updateReminder", "id": record["id"]})

        fields = ReminderFields(self.labels, submit, record)
        panel.append(fields)
        panel.append(self.editor_status)
        actions = Gtk.Box(spacing=8, halign=Gtk.Align.END)
        actions.append(self.button("cancel", lambda _: self.editor.close()))
        actions.append(self.button("save", submit))
        panel.append(actions)
        self.editor.present()
        fields.name.grab_focus()

    def close_editor(self, *_):
        if self.pending:
            return True
        self.editor = None
        return False

    def save_reminder(self, fields, status, request):
        try:
            due = fields.due()
        except (ValueError, OverflowError, OSError):
            status.set_text(self.labels["invalidDueTime"])
            return
        self.run({**request, "label": fields.name.get_text(), "dueAt": due})

    def load(self, page):
        if self.plant_id:
            operation = "listStages" if self.view == "cycle" else "listReminders"
            self.run({"operation": operation, "plantId": self.plant_id, "page": page})
            return
        request = {"operation": "listAgenda", "page": page, "dayStarts": self.calendar.boundaries(),
                   "history": self.history.get_active()}
        if self.site_id:
            request["siteId"] = self.site_id
        if self.day:
            midnight = datetime.combine(self.day, time.min)
            request["from"] = max(0, local_millis(midnight))
            request["until"] = local_millis(midnight + timedelta(days=1))
        self.run(request)

    def run(self, request):
        if self.pending or self.closed:
            return
        self.pending = threading.Event()
        self.panel.set_sensitive(False)
        if self.editor:
            self.editor.set_sensitive(False)
            self.editor_status.set_text(self.labels["busy"])
        else:
            self.status.set_text(self.labels["busy"])
        job = self.worker.submit(self.engine.execute, request, self.pending)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, request))

    def finish(self, future, request):
        self.pending = None
        if self.closed:
            return False
        self.panel.set_sensitive(True)
        try:
            reply = future.result()
        except (OSError, ValueError):
            reply = {"error": "storageUnavailable"}
        if error := reply.get("error"):
            if self.editor:
                self.editor.set_sensitive(True)
            status = self.editor_status if self.editor else self.status
            status.set_text(self.labels.get(error, self.labels["storageUnavailable"]))
            return False
        if "page" not in request:
            if self.editor:
                self.editor.close()
            if request["operation"] in ("addReminder", "updateReminder", "completeReminder", "recordStage"):
                if self.view == "agenda" and self.owner.depth == 1:
                    self.refresh_parent = True
                self.alerts.refresh()
            if request["operation"] == "addReminder":
                self.fields.name.set_text("")
            elif request["operation"] == "recordStage":
                self.stage_saved()
                return False
            self.load(1)
            return False
        if self.view == "agenda":
            history = request["history"]
            if (history != self.history.get_active() or request.get("siteId") != self.site_id
                    or ("from" in request and self.day is None)):
                self.load(1)
                return False
            self.calendar.render(reply["dayCounts"], "agendaActivityCount" if history else "pendingCount")
            if not history and self.alerts.read_failures and not self.alerts.timer:
                self.alerts.refresh()
        self.page = request["page"]
        self.previous.set_sensitive(self.page > 1)
        self.next.set_sensitive(reply["hasNext"])
        while child := self.rows.get_first_child():
            self.rows.remove(child)
        records = reply["data"]
        if self.view == "cycle":
            self.stage_fields.set_options(reply.get("stageOptions"))
            if self.page == 1 and records:
                self.current = records[0]["stage"]
                self.show_weight()
            empty = "emptyCycle"
        elif request.get("history"):
            empty = "emptyAgendaHistory"
        else:
            empty = "emptyDay" if not self.plant_id and self.day else "emptyReminders"
        self.status.set_text("" if records else self.labels[empty])
        for index, record in enumerate(records):
            self.add_row(record, self.page == 1 and index == 0)
        return False

    def add_row(self, record, first):
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=6, margin_top=8, margin_bottom=8)
        if self.view == "cycle":
            if first:
                box.append(Gtk.Label(label=self.labels["currentStage"], xalign=0, css_classes=["dim-label"]))
            title = record.get("stageName") or self.labels.get(record["stage"], record["stage"])
            box.append(text(with_icon(record.get("stageIcon"), title)))
            if name := record.get("actionName"):
                box.append(text(name))
            if weight := record.get("harvestWeightGrams"):
                box.append(text(self.labels["harvestWeightGrams"] + " · " + display_number(weight)))
            box.append(text(timestamp(record["startedAt"])))
            if due := record.get("stageDueAt"):
                box.append(text(self.labels["stageDue"] + " · " + timestamp(due)))
        else:
            activity = record.get("activityKey")
            historical = bool(activity) or self.view == "agenda" and self.history.get_active()
            if historical:
                box.append(text(self.labels.get(activity, self.labels["agendaHistory"])))
            if record.get("label"):
                box.append(text(record["label"]))
            if not self.plant_id:
                plant = record.get("plantName") or record["strain"]
                caption = f'{plant} #{record["plantId"][:8]}'
                box.append(text(caption if self.site_id else f'{record["siteName"]} · {caption}'))
            if historical:
                box.append(text(timestamp(record["dueAt"])))
            else:
                details, overdue = reminder_details(self.labels, record["dueAt"], record.get("reminderStage"),
                                                   record.get("reminderStageName"))
                info = text(details)
                info.add_css_class("warning" if overdue else "dim-label")
                box.append(info)
                box.append(self.reminder_actions(record))
        self.rows.append(Gtk.ListBoxRow(child=box, activatable=False))

    def reminder_actions(self, record):
        actions = Gtk.Box(spacing=8, halign=Gtk.Align.START)
        edit = self.button("edit", lambda _: self.edit_reminder(record))
        edit.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["edit"] + " · " + record["label"]])
        actions.append(edit)
        done = self.button("complete", lambda _: self.run({"operation": "completeReminder", "id": record["id"]}))
        done.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["complete"] + " · " + record["label"]])
        actions.append(done)
        return actions

    def close_panel(self, *_):
        self.closed = True
        if self.refresh_parent and not self.owner.closed:
            self.owner.run(self.owner.page, refresh_context=True)
        if not self.plant_id:
            self.alerts.hint = None
        if self.pending:
            self.pending.set()
        return False

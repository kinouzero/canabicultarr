"""Standalone strain catalog. All reads and writes go through the local engine."""

import threading

from gi.repository import GLib, Gtk

from cards import caption, card_heading, cover, strain_summary


def traits_label(item, labels):
    traits = item.get("traits") or {}
    keys = [traits.get("classification"), "triploid" if traits.get("isTriploid") else None,
            "f1" if traits.get("isF1") else None, traits.get("seedType")]
    return " · ".join(labels["trait_" + key] for key in keys if key)


class StrainCatalog(Gtk.Window):
    sorts = ("name", "recent", "oldest")

    def __init__(self, owner, plant=None, select=None, parent=None):
        self.labels = owner.labels
        self.owner = owner
        self.select = select
        self.plant = plant
        super().__init__(title=self.labels["strains"], transient_for=parent or owner, modal=True,
                         default_width=560, default_height=600, destroy_with_parent=True)
        self.page = 1
        self.pending = None
        self.current = None
        self.term = ""
        self.connect("close-request", self.close_request)
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16,
                       margin_end=16, margin_top=16, margin_bottom=16)
        self.set_child(root)
        self.stack = Gtk.Stack(vexpand=True)
        root.append(self.stack)
        self.status = Gtk.Label(wrap=True, xalign=0, visible=False)
        root.append(self.status)
        listing = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        self.stack.add_named(listing, "list")
        tools = Gtk.Box(spacing=8)
        listing.append(tools)
        self.search = Gtk.SearchEntry(placeholder_text=self.labels["searchStrains"], hexpand=True)
        self.search.connect("search-changed", self.search_changed)
        self.search.connect("activate", self.search_changed)
        tools.append(self.search)
        self.order = Gtk.DropDown.new_from_strings([self.labels[key] for key in ("sortName", "sortNewest", "sortOldest")])
        self.order.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["sortStrains"]])
        self.order.connect("notify::selected", lambda *_: self.load(1))
        tools.append(self.order)
        summary = Gtk.Box(spacing=8)
        listing.append(summary)
        self.total = Gtk.Label(xalign=0, hexpand=True, css_classes=["heading"])
        summary.append(self.total)
        self.toggle = Gtk.ToggleButton(label=self.labels["selectStrains"], visible=not select and not plant)
        self.toggle.connect("toggled", self.toggle_selection)
        summary.append(self.toggle)
        self.add = self.button("addStrain", lambda _: self.edit(), True)
        summary.append(self.add)
        self.batch = Gtk.Box(spacing=10, visible=False)
        self.select_page = Gtk.ToggleButton(label=self.labels["selectPage"])
        self.select_page.connect("clicked", self.toggle_page)
        self.count = Gtk.Label(hexpand=True, xalign=0, wrap=True)
        self.edit_batch = self.button("editStrains", self.open_batch, True)
        self.batch.append(self.select_page)
        self.batch.append(self.count)
        self.batch.append(self.edit_batch)
        listing.append(self.batch)
        self.rows = Gtk.ListBox(css_classes=["boxed-list"], selection_mode=Gtk.SelectionMode.NONE)
        self.rows.connect("row-activated", self.open_row)
        self.rows.connect("selected-rows-changed", self.update_count)
        listing.append(Gtk.ScrolledWindow(child=self.rows, vexpand=True))
        nav = Gtk.Box(spacing=8, homogeneous=True)
        self.prev = self.button("previous", lambda _: self.load(self.page - 1))
        self.next = self.button("next", lambda _: self.load(self.page + 1))
        nav.append(self.prev)
        nav.append(self.button("refresh", lambda _: self.load(self.page)))
        nav.append(self.next)
        listing.append(nav)
        self.editor = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        self.stack.add_named(self.editor, "edit")
        self.batch_editor = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        self.stack.add_named(self.batch_editor, "batch")
        self.actions = (self.add, self.order, self.rows, nav, self.editor, self.batch, self.batch_editor)
        self.choices = {"classification": ("indica", "sativa", "hybrid"), "seedType": ("feminized", "regular", "auto")}
        self.fields = self.build_form(self.editor)
        actions = Gtk.Box(spacing=8)
        self.view_plants = self.button("catalogViewPlants", self.show_plants)
        self.view_plants.set_visible(False)
        actions.append(self.view_plants)
        cancel = self.button("cancel", lambda _: self.close() if self.plant else self.load(self.page))
        cancel.set_hexpand(True)
        cancel.set_halign(Gtk.Align.END)
        actions.append(cancel)
        self.save = self.button("save", self.submit, True)
        actions.append(self.save)
        self.editor.append(actions)
        self.notice = None
        self.conflict = False
        if not plant and not select:
            self.batch_editor.append(Gtk.Label(label=self.labels["strainBatchHint"], wrap=True, xalign=0))
            self.batch_save = self.button("save", self.submit_batch, True)
            self.batch_cancel = self.button("cancel", self.cancel_batch)
            self.batch_fields = self.build_form(self.batch_editor, batch=True)
            footer = Gtk.Box(spacing=8, halign=Gtk.Align.END)
            footer.append(self.batch_cancel)
            footer.append(self.batch_save)
            self.batch_editor.append(footer)
        if plant:
            self.run(dict(operation="getStrain", id=plant["strainId"]))
        else:
            self.load(1)

    def build_form(self, editor, batch=False):
        form = Gtk.Grid(column_spacing=12, row_spacing=10, margin_end=8)
        editor.append(Gtk.ScrolledWindow(child=form, vexpand=True))
        fields = {}
        for index, key in enumerate(("strain", "classification", "seedType", "isTriploid", "isF1",
                                     "thc", "cbd", "theoreticalYield", "lineage", "aroma",
                                     "reportedEffects", "sourceUrl", "notes")):
            if batch and key in ("strain", "notes"):
                continue
            title = self.labels[{"isTriploid": "trait_triploid", "isF1": "trait_f1"}.get(key, key)]
            if key in self.choices:
                choices = [self.labels["trait_" + value] for value in self.choices[key]]
                prefix = ["keepValue", "clearValue"] if batch else ["unspecified"]
                field = Gtk.DropDown.new_from_strings([self.labels[k] for k in prefix] + choices)
            elif key in ("isF1", "isTriploid"):
                field = (Gtk.DropDown.new_from_strings([self.labels[k] for k in ("keepValue", "yes", "no")])
                         if batch else Gtk.Switch(halign=Gtk.Align.START))
            elif key == "notes":
                field = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, height_request=90)
            else:
                field = Gtk.Entry()
            form.attach(Gtk.Label(label=title, xalign=0), 0, index, 1, 1)
            field.update_property([Gtk.AccessibleProperty.LABEL], [title])
            field.set_hexpand(True)
            form.attach(field, 1, index, 1, 1)
            fields[key] = field
            if batch:
                field.connect("notify::selected" if isinstance(field, Gtk.DropDown) else "changed", self.batch_changed)
        return fields

    def toggle_selection(self, button):
        active = button.get_active()
        button.set_label(self.labels["cancelSelection" if active else "selectStrains"])
        self.rows.set_selection_mode(Gtk.SelectionMode.MULTIPLE if active else Gtk.SelectionMode.NONE)
        self.batch.set_visible(active)
        self.add.set_visible(not active)
        for row in self.rows:
            row.set_activatable(not active)
            row.photos.set_visible(not active)
        self.update_count()

    def update_count(self, *_):
        count = len(self.rows.get_selected_rows())
        self.count.set_text(f'{count} · {self.labels["selectedStrains"]}')
        self.edit_batch.set_sensitive(count > 0)
        self.select_page.set_active(count > 0 and self.rows.get_row_at_index(count) is None)

    def toggle_page(self, button):
        if button.get_active():
            self.rows.select_all()
        else:
            self.rows.unselect_all()

    def open_batch(self, *_):
        self.versions = {row.record["id"]: row.record["version"] for row in self.rows.get_selected_rows()}
        if not self.versions or self.pending:
            return
        self.conflict = False
        for field in self.batch_fields.values():
            if isinstance(field, Gtk.DropDown):
                field.set_selected(0)
            else:
                field.set_text("")
        self.batch_save.set_sensitive(False)
        self.batch_save.set_label(f'{self.labels["save"]} ({len(self.versions)})')
        self.status.set_visible(False)
        self.set_title(self.labels["editStrains"])
        self.stack.set_visible_child_name("batch")
        self.batch_fields["classification"].grab_focus()

    def batch_changes(self):
        changes = {}
        for key, field in self.batch_fields.items():
            if isinstance(field, Gtk.DropDown):
                index = field.get_selected()
                if index:
                    options = ("", *self.choices[key]) if key in self.choices else (True, False)
                    changes[key] = options[index - 1]
            elif text := field.get_text().strip():
                changes[key] = text
        return changes

    def batch_changed(self, *_):
        self.batch_save.set_sensitive(not self.conflict and bool(self.batch_changes()))

    def submit_batch(self, *_):
        if self.pending or self.conflict:
            return
        if changes := self.batch_changes():
            self.run(dict(operation="batchStrains", versions=self.versions, changes=changes))

    def cancel_batch(self, *_):
        if self.conflict:
            self.load(self.page)
            return
        self.set_title(self.labels["strains"])
        self.stack.set_visible_child_name("list")
        self.status.set_visible(False)
        self.edit_batch.grab_focus()

    def button(self, key, action, primary=False):
        button = Gtk.Button(label=self.labels[key], css_classes=["suggested-action"] if primary else [])
        button.connect("clicked", action)
        return button

    def close_request(self, *_):
        if self.pending:
            self.pending.set()
        return False

    def search_changed(self, *_):
        if not self.pending and self.stack.get_visible_child_name() == "list" and self.term != self.search.get_text():
            self.load(1)

    def load(self, page):
        self.toggle.set_active(False)
        self.toggle.set_sensitive(False)
        self.term = self.search.get_text()
        self.page = page
        self.set_title(self.labels["strains"])
        self.stack.set_visible_child_name("list")
        self.run(dict(operation="listStrains", page=page, search=self.term,
                      sort=self.sorts[self.order.get_selected()], includeCovers=not self.select))

    def open_row(self, _, row):
        if self.toggle.get_active():
            return
        if self.select:
            self.select(row.record["name"])
            self.close()
        else:
            self.edit(row.record)

    def show_plants(self, *_):
        owner = self.owner
        if self.pending or owner.pending or not self.current or self.select or owner.depth not in (1, 2):
            return
        self.close()
        if owner.depth == 2:
            owner.parents.pop()
            owner.current_plant = None
        owner.dashboard.open(owner.parents[0][1])
        owner.dashboard.clear(False)
        owner.dashboard.set_strain(self.current)
        owner.show_page(1)

    def edit(self, item=None):
        self.current = item
        self.view_plants.set_visible(bool(item and not self.select and self.owner.depth in (1, 2)))
        self.set_title(self.labels["editStrain" if item else "addStrain"])
        values = item["traits"] | {"strain": item["name"]} if item else {}
        for key, field in self.fields.items():
            value = values.get(key)
            if key in self.choices:
                field.set_selected(self.choices[key].index(value) + 1 if value else 0)
            elif isinstance(field, Gtk.Switch):
                field.set_active(bool(value))
            elif isinstance(field, Gtk.TextView):
                field.get_buffer().set_text(value or "")
            else:
                field.set_text(value or "")
        self.status.set_visible(False)
        self.stack.set_visible_child_name("edit")
        self.fields["strain"].grab_focus()

    def submit(self, *_):
        traits = {}
        for key, field in self.fields.items():
            if key in self.choices:
                index = field.get_selected()
                traits[key] = self.choices[key][index - 1] if index else None
            elif isinstance(field, Gtk.Switch):
                traits[key] = field.get_active()
            elif isinstance(field, Gtk.TextView):
                buffer = field.get_buffer()
                traits[key] = buffer.get_text(*buffer.get_bounds(), False)
            else:
                traits[key] = field.get_text()
        request = dict(operation="saveStrain", name=traits.pop("strain"), traits=traits)
        if self.current:
            request.update(id=self.current["id"], version=self.current["version"])
        self.save.grab_focus()
        self.run(request)

    def run(self, request):
        if self.pending or self.owner.closed:
            return
        self.status.set_visible(False)
        self.pending = threading.Event()
        for action in self.actions:
            action.set_sensitive(False)
        job = self.owner.worker.submit(self.owner.engine.execute, request, self.pending)
        job.add_done_callback(lambda future: GLib.idle_add(self.finish, future, request["operation"]))

    def finish(self, future, operation):
        if self.pending.is_set() or self.owner.closed:
            return False
        self.pending = None
        for action in self.actions:
            action.set_sensitive(True)
        try:
            result = future.result()
        except (ValueError, OSError):
            result = {"error": "storageUnavailable"}
        if result.get("error"):
            self.notice = None
            if operation == "batchStrains" and result["error"] == "strainBatchConflict":
                self.conflict = True
                self.batch_save.set_sensitive(False)
            self.status.set_text(self.labels.get(result["error"], self.labels["storageUnavailable"]))
            self.status.set_visible(True)
        elif operation == "getStrain":
            self.edit(result["data"][0])
        elif operation == "batchStrains":
            self.notice = "strainsSaved"
            self.load(self.page)
            if self.owner.depth == 1:
                self.owner.run(self.owner.page)
        elif operation == "saveStrain":
            item = result["data"][0]
            if self.owner.dashboard.strain_id == item["id"]:
                self.owner.dashboard.set_strain(item)
            if self.plant:
                self.plant.update(strain=item["name"], traits=item["traits"])
                self.owner.set_plant_context(self.plant)
                self.close()
            elif self.select:
                self.select(item["name"])
                self.close()
            else:
                self.search.set_text("")
                self.load(1)
            if self.owner.depth == 1 and not self.select:
                self.owner.run(self.owner.page)
        else:
            while child := self.rows.get_first_child():
                self.rows.remove(child)
            for record in result["data"]:
                row = Gtk.ListBoxRow()
                row.record = record
                line = Gtk.Box(spacing=12, margin_top=10, margin_bottom=10, margin_start=10, margin_end=10)
                if not self.select:
                    line.append(cover(record.get("cover"), compact=True))
                content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, valign=Gtk.Align.CENTER)
                content.append(card_heading(record["name"], record["id"]))
                line.append(content)
                if summary := traits_label(record, self.labels):
                    content.append(caption("seed", summary))
                if not self.select:
                    strain_summary(content, self.labels, record.get("traits") or {})
                    photos = self.button("strainPhotos", lambda _, item=record: self.owner.open_gallery(
                        self, "strainPhotos", item["id"], item["name"]))
                    photos.update_property([Gtk.AccessibleProperty.LABEL],
                                           [self.labels["strainPhotos"] + " · " + record["name"]])
                    photos.set_halign(Gtk.Align.START)
                    row.photos = photos
                    photos.set_valign(Gtk.Align.CENTER)
                    line.append(photos)
                row.set_child(line)
                self.rows.append(row)
            self.total.set_text(f'{self.labels["strains"]} · {result["strainCount"]}')
            self.prev.set_sensitive(self.page > 1)
            self.next.set_sensitive(result["hasNext"])
            self.toggle.set_sensitive(bool(result["data"]))
            self.status.set_text(self.labels[self.notice or "emptyStrains"])
            self.status.set_visible(bool(self.notice) or not result["data"])
            self.notice = None
            self.search.grab_focus()
            self.search_changed()
        return False

"""Private folders in the standalone profile."""

import threading
from dataclasses import dataclass
from pathlib import Path

from gi.repository import Gio, GLib, Gtk, Pango

from cards import card_time, icon, short_label
from connection import save_copy
from display_locale import display_date, display_number
from image_tools import PhotoPreview, texture


FORMATS = {"": "fileAllFormats", "image": "fileImages", "pdf": "filePdf"}
SORTS = {"newest": "sortNewest", "oldest": "sortOldest", "name": "sortName", "size": "sortLargest"}


def file_size(labels, size):
    if size < 1024:
        return f'{size} {labels["fileBytes"]}'
    divisor, unit = (1024, "fileKiB") if size < 1024 ** 2 else (1024 ** 2, "fileMiB")
    value = display_number(f"{size / divisor:.1f}".removesuffix(".0"))
    return f"{value} {labels[unit]}"


def preview_document(owner, result, entry_file):
    documents = result.get("data") or []
    if len(documents) != 1:
        return False
    file = documents[0]
    if not file.get("path") or file["id"] != entry_file:
        return False
    if file["mimeType"].startswith("image/"):
        PhotoPreview(owner, file.get("title") or file["name"], file["path"]).present()
        return True
    if file["mimeType"] == "application/pdf":
        try:
            reader = Gio.AppInfo.get_default_for_type("application/pdf", False)
            return reader and reader.launch([Gio.File.new_for_path(file["path"])], None)
        except GLib.Error:
            return False
    return False


def pick_media(window, title, accept, *, pdf=False, multiple=False):
    chooser = Gtk.FileChooserNative.new(window.labels[title], window, Gtk.FileChooserAction.OPEN,
                                        window.labels["choose"], window.labels["cancel"])
    allowed = Gtk.FileFilter()
    for mime in ("image/jpeg", "image/png", "image/webp"):
        allowed.add_mime_type(mime)
    if pdf:
        allowed.add_mime_type("application/pdf")
    chooser.add_filter(allowed)
    chooser.set_select_multiple(multiple)
    chooser.set_modal(True)
    window.chooser = chooser

    def selected(dialog, response):
        if response == Gtk.ResponseType.ACCEPT and not window.closed:
            files = dialog.get_files() if multiple else [dialog.get_file()]
            if len(files) > 10:
                window.status.set_text(window.labels["entryFilesLimit"])
            elif files and all(file and file.get_path() for file in files):
                paths = [Path(file.get_path()) for file in files]
                accept(paths if multiple else paths[0])
            else:
                window.status.set_text(window.labels["invalidDocument" if pdf else "invalidMedia"])
        dialog.destroy()
        window.chooser = None

    chooser.connect("response", selected)
    chooser.show()


@dataclass(frozen=True)
class MoveSource:
    folder: str | None
    page: int
    term: str
    item: dict | None
    ids: tuple[str, ...]


class FileExplorer(Gtk.Window):
    def __init__(self, owner):
        self.labels = owner.labels
        self.worker = owner.worker
        self.engine = owner.engine
        super().__init__(transient_for=owner, modal=True, destroy_with_parent=True,
                         default_width=816, default_height=640, title=self.labels["fileExplorer"])
        self.pending = self.editor = self.chooser = self.moving = None
        self.version_source = None
        self.closed = self.selecting = False
        self.last = None
        self.resetting = False
        self.restore_ids = ()
        self.connect("close-request", self.close_request)
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16, margin_end=16,
                       margin_top=16, margin_bottom=16)
        self.set_child(root)
        self.tools = Gtk.Box(spacing=8)
        self.up = self.button("back", self.go_up, "arrowLeft")
        self.root_button = self.button("rootFolder", lambda: self.open_folder(None), "home")
        self.trail = Gtk.Box(spacing=6, hexpand=True)
        self.select = Gtk.ToggleButton()
        self.select.connect("toggled", self.toggle_selection)
        self.refresh = self.button("refresh", lambda: self.load(self.page), "refresh")
        self.new_folder = self.button("newFolder", self.edit_folder, "folder")
        self.import_file = self.button("importFile", self.pick, "plus")
        self.import_file.add_css_class("suggested-action")
        for control in (self.up, self.root_button, self.trail, self.select, self.refresh, self.new_folder, self.import_file):
            self.tools.append(control)
        root.append(self.tools)
        self.filters = Gtk.Box(spacing=12)
        self.search = Gtk.SearchEntry(placeholder_text=self.labels["searchFolder"], hexpand=True)
        self.search.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["searchFolder"]])
        self.search_handler = self.search.connect("search-changed", self.search_changed)
        self.search.connect("activate", self.search_changed)
        self.search.connect("changed", lambda *_: self.select.set_active(False))
        self.order = self.picker("catalogSort", SORTS.values())
        self.format = self.picker("fileFormat", FORMATS.values())
        self.filter = self.picker("fileExplorer", ("activeFiles", "archivedFiles"))
        self.reset = self.button("clearFilters", self.reset_filters, "close")
        for child in (self.search, self.order, self.format, self.filter, self.reset):
            self.filters.append(child)
        root.append(self.filters)
        self.batch = Gtk.Box(spacing=8)
        self.count = Gtk.Label(hexpand=True, xalign=0, ellipsize=Pango.EllipsizeMode.END)
        self.select_page = self.button("selectPage", self.select_all, "check", text=True)
        self.batch_move = self.button("moveFile", self.start_move, "folder", text=True)
        self.archive = self.button("archiveFiles", self.confirm_archive)
        for child in (self.count, self.select_page, self.batch_move, self.archive):
            self.batch.append(child)
        root.append(self.batch)
        self.destination = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.END)
        root.append(self.destination)
        self.actions = Gtk.Box(spacing=8, homogeneous=True)
        self.cancel = self.button("cancel", self.cancel_move)
        self.move_here = self.button("moveHere", self.move)
        self.move_here.add_css_class("suggested-action")
        self.actions.append(self.cancel)
        self.actions.append(self.move_here)
        root.append(self.actions)
        self.status_line = Gtk.Box(spacing=12)
        self.status_icon = icon("file", 22)
        self.status = Gtk.Label(xalign=0, wrap=True)
        self.status.connect("notify::label", lambda label, _: self.status_line.set_visible(bool(label.get_text())))
        self.status_line.append(self.status_icon)
        self.status_line.append(self.status)
        root.append(self.status_line)
        self.rows = Gtk.ListBox(css_classes=["boxed-list", "file-list"], selection_mode=Gtk.SelectionMode.NONE,
                                valign=Gtk.Align.START, show_separators=True)
        self.rows.connect("row-activated", self.open_row)
        self.scroll = Gtk.ScrolledWindow(child=self.rows, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        root.append(self.scroll)
        self.nav = Gtk.Box(spacing=12, halign=Gtk.Align.END)
        self.prev = self.button("previous", lambda: self.load(self.page - 1), "chevronLeft")
        self.next = self.button("next", lambda: self.load(self.page + 1), "chevronRight")
        self.page_number = Gtk.Label(css_classes=["heading"])
        self.nav.append(self.prev)
        self.nav.append(self.page_number)
        self.nav.append(self.next)
        root.append(self.nav)
        self.set_button(self.select, "selectFiles", "check")
        self.open_folder(None)

    def button(self, key, callback, symbol=None, name=None, *, text=False):
        button = Gtk.Button(valign=Gtk.Align.CENTER)
        self.set_button(button, key, symbol, name, text=text)
        button.connect("clicked", lambda _: callback())
        return button

    def set_button(self, button, key, symbol, name=None, *, text=False):
        label = self.labels[key]
        hint = label + " · " + name if name else label
        button.update_property([Gtk.AccessibleProperty.LABEL], [hint])
        if not symbol:
            button.set_label(label)
            return
        if text:
            content = Gtk.Box(spacing=8)
            content.append(icon(symbol))
            content.append(Gtk.Label(label=label))
            button.set_child(content)
        else:
            button.set_child(icon(symbol))
            button.set_tooltip_text(hint)

    def picker(self, label, keys):
        picker = Gtk.DropDown.new_from_strings([self.labels[key] for key in keys])
        picker.update_property([Gtk.AccessibleProperty.LABEL], [self.labels[label]])
        picker.set_tooltip_text(self.labels[label])
        picker.connect("notify::selected", self.search_changed)
        return picker

    def close_request(self, *_):
        self.closed = True
        if self.pending:
            self.pending.set()
        return False

    def search_changed(self, *_):
        if (not self.pending and not self.version_source and not self.resetting and not self.closed
                and self.last != self.criteria()):
            self.restore_ids = ()
            self.load(1)

    def criteria(self):
        return dict(search=self.search.get_text().strip(), archived=self.archived,
                    sort="newest" if self.moving else tuple(SORTS)[self.order.get_selected()],
                    format="" if self.moving else tuple(FORMATS)[self.format.get_selected()])

    def reset_filters(self):
        self.resetting = True
        self.search.set_text("")
        if not self.moving:
            for picker in (self.order, self.format, self.filter):
                picker.set_selected(0)
        self.resetting = False
        self.search_changed()
        self.search.grab_focus()

    def update_trail(self):
        while child := self.trail.get_first_child():
            self.trail.remove(child)
        names = [self.labels["rootFolder"]] + [row["name"] for row in self.path]
        if self.version_source:
            names = [self.labels["fileVersions"], self.file_label(self.version_source)]
            self.trail.append(icon("clock"))
            self.trail.append(Gtk.Label(label=names[0]))
        elif len(self.path) > 2:
            # Keep deep paths navigable without widening the window.
            entries = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
            scroll = Gtk.ScrolledWindow(child=entries, propagate_natural_height=True, max_content_height=300,
                                        min_content_width=224, hscrollbar_policy=Gtk.PolicyType.NEVER)
            popover = Gtk.Popover(child=scroll)
            menu = Gtk.MenuButton(child=icon("more"), tooltip_text=self.labels["chooseFolder"], popover=popover)
            menu.update_property([Gtk.AccessibleProperty.LABEL], [self.labels["chooseFolder"]])
            self.trail.append(menu)
            for parent in self.path[:-2]:
                link = Gtk.Button(child=short_label(parent["name"]), css_classes=["flat"])
                link.connect("clicked", lambda _, target=parent["id"]: self.open_folder(target))
                entries.append(link)
        if not self.version_source and len(self.path) > 1:
            self.trail.append(icon("chevronRight", 14))
            parent = self.path[-2]
            name = short_label(parent["name"])
            name.set_max_width_chars(18)
            name.set_hexpand(False)
            link = Gtk.Button(child=name, css_classes=["flat"])
            link.connect("clicked", lambda _: self.open_folder(parent["id"]))
            self.trail.append(link)
        if self.version_source or self.path:
            self.trail.append(icon("chevronRight", 14))
        if not self.version_source:
            self.trail.append(icon("folder", 20))
        self.trail.append(short_label(names[-1], "heading"))
        self.trail.set_tooltip_text("  ›  ".join(names))

    def show_versions(self, item):
        self.version_source = item
        self.return_page = self.page
        self.page = 1
        self.ready = False
        self.clear()
        self.update_trail()
        self.load(1)

    def go_up(self):
        if self.version_source:
            self.open_folder(self.folder, self.return_page, self.term)
        else:
            self.open_folder(self.path[-1]["parentId"])

    def open_folder(self, folder, page=1, term="", notice=None):
        self.version_source = None
        self.filters.set_visible(True)
        self.folder = folder
        self.path = []
        self.ready = False
        self.page = page
        # GTK clears the entry first. Ignore that interim search to preserve the page and save notice.
        with self.search.handler_block(self.search_handler):
            self.search.set_text(term)
        self.search.grab_focus()
        self.clear()
        self.load(page, notice)

    @property
    def archived(self):
        return self.filter.get_selected() == 1

    def load(self, page, notice=None):
        if self.version_source:
            self.run(dict(operation="documentVersions", id=self.version_source["id"], page=page))
            return
        self.select.set_active(False)
        criteria = self.criteria()
        if criteria != self.last:
            self.clear()
            self.ready = False
            self.nav.set_visible(False)
        self.last = criteria
        self.term = self.last["search"]
        self.run(dict(operation="browseFolder", folderId=self.folder, page=page,
                      foldersOnly=self.moving is not None, **self.last), notice)

    def open_row(self, _, row):
        if self.selecting:
            row.check.set_active(not row.check.get_active())
        else:
            row.zoom.emit("clicked")

    def toggle_selection(self, button):
        self.selecting = button.get_active()
        self.set_button(button, "cancelSelection" if self.selecting else "selectFiles",
                        "close" if self.selecting else "check")
        self.set_button(self.archive, "restoreFiles" if self.archived else "archiveFiles",
                        "arrowUp" if self.archived else "archive", text=True)
        for row in self.rows:
            if row.record["operation"] == "document":
                row.check.set_visible(self.selecting)
                row.details.set_visible(not self.selecting)
                row.check.set_active(self.selecting and row.record["id"] in self.restore_ids)
            elif not self.moving:
                for action in (row.move, row.rename, row.delete):
                    action.set_visible(not self.selecting)
        self.update_count()
        self.controls()

    def select_all(self):
        for row in self.rows:
            if row.record["operation"] == "document":
                row.check.set_active(True)

    def selected_ids(self):
        return tuple(row.record["id"] for row in self.rows
                     if row.record["operation"] == "document" and row.check.get_active())

    def selection_label(self, count):
        return f'{count} · {self.labels["selectedFiles"]}'

    def update_count(self, *_):
        count = len(self.selected_ids())
        self.count.set_text(self.selection_label(count))
        self.select_page.set_sensitive(count < sum(row.record["operation"] == "document" for row in self.rows))
        self.batch_move.set_sensitive(count > 0)
        self.archive.set_sensitive(count > 0)

    def clear(self):
        self.rows.set_visible(False)
        while child := self.rows.get_first_child():
            self.rows.remove(child)

    def controls(self):
        for control in (self.tools, self.actions, self.rows, self.nav, self.filter, self.order, self.format, self.batch):
            control.set_sensitive(not self.pending)
        history = self.version_source is not None
        self.root_button.set_visible(not history and self.folder is not None)
        self.up.set_visible(history or len(self.path) > 1)
        self.filters.set_visible(not history)
        self.new_folder.set_sensitive(self.ready)
        self.import_file.set_sensitive(self.ready)
        self.new_folder.set_visible(not history and not self.selecting)
        self.import_file.set_visible(not history and not self.moving and not self.archived and not self.selecting)
        for picker in (self.order, self.format, self.filter):
            picker.set_visible(not self.moving)
        filtered = self.search.get_text() or (not self.moving and any(
            picker.get_selected() for picker in (self.order, self.format, self.filter)))
        self.reset.set_sensitive(not self.pending and bool(filtered))
        self.select.set_visible(not history and not self.moving)
        self.select.set_sensitive(not self.pending and self.ready and
                                  any(row.record["operation"] == "document" for row in self.rows))
        self.batch.set_visible(self.selecting)
        self.destination.set_visible(bool(self.moving))
        self.actions.set_visible(bool(self.moving))
        if self.moving:
            item = self.moving.item
            name = item["name"] if item else self.selection_label(len(self.moving.ids))
            self.destination.set_text(self.labels["movingTo"] + " · " + name)
            self.move_here.set_sensitive(self.ready and self.folder != self.moving.folder and
                                         not any(item and parent["id"] == item["id"] for parent in self.path))

    def pick(self, item=None):
        def selected(path):
            request = dict(operation="addDocument", name=path.name, folderId=self.folder)
            if item:
                request.update(operation="replaceDocument", id=item["id"])
            self.run(request, "fileReplaced" if item else "fileImported", path)
        pick_media(self, "replaceFile" if item else "importFile", selected, pdf=True)

    @staticmethod
    def file_label(item):
        title = item.get("title")
        return f'{title} · {item["name"]}' if title and title != item["name"] else item["name"]

    def edit_info(self, item):
        if self.pending or self.editor or self.selecting or self.moving or self.version_source:
            return

        def submit(dialog):
            title = dialog.field.get_text().strip()
            buffer = dialog.description.get_buffer()
            description = buffer.get_text(*buffer.get_bounds(), False).strip()
            if not title or len(description) > 2000:
                dialog.error.set_text(self.labels["fileDescriptionInvalid" if title else "fileTitleInvalid"])
                dialog.error.set_visible(True)
                (dialog.description if title else dialog.field).grab_focus()
                return
            request = dict(operation="updateDocumentInfo", id=item["id"], title=title, description=description or None,
                           metadataVersion=item["metadataVersion"], folderId=self.folder, archived=self.archived)
            self.run(request, "fileInfoSaved")

        self.open_editor("editFileInfo", submit, item["name"], info=item)

    def delete_file(self, item):
        def submit(_):
            self.run(dict(operation="deleteDocument", id=item["id"], folderId=self.folder), "fileDeleted")

        self.open_editor("deleteFile", submit, self.file_label(item), "confirmDeleteFile")

    def start_move(self, item=None):
        self.moving = MoveSource(self.folder, self.page, self.term, item, self.selected_ids())
        self.open_folder(self.folder)

    def cancel_move(self):
        source = self.moving
        self.moving = None
        self.restore_ids = source.ids
        self.open_folder(source.folder, source.page, source.term)

    def move(self):
        item = self.moving.item
        source = self.moving.folder
        if item and item["operation"] == "folder":
            request = dict(operation="saveFolder", id=item["id"], version=item["version"],
                           name=item["name"], parentId=self.folder)
        else:
            request = dict(operation="moveDocuments", ids=[item["id"]] if item else self.moving.ids,
                           fromFolderId=source, folderId=self.folder, archived=self.archived)
        self.run(request, "fileMoved" if item else "filesMoved")

    def edit_folder(self, item=None, delete=False):
        key = "deleteFolder" if delete else "renameFolder" if item else "newFolder"

        def submit(dialog):
            if delete:
                self.run(dict(operation="deleteFolder", id=item["id"], version=item["version"]), "folderDeleted")
            else:
                request = dict(operation="saveFolder", name=dialog.field.get_text(), parentId=self.folder)
                if item:
                    request.update(id=item["id"], version=item["version"])
                self.run(request, "folderUpdated" if item else "folderCreated")

        self.open_editor(key, submit, item["name"] if item else "", "confirmDeleteFolder" if delete else None)

    def confirm_archive(self):
        ids = self.selected_ids()
        restore = self.archived

        def submit(_):
            self.run(dict(operation="setDocumentsArchived", ids=ids, folderId=self.folder, archived=not restore),
                     "filesRestored" if restore else "filesArchived")

        self.open_editor("restoreFiles" if restore else "archiveFiles", submit, self.selection_label(len(ids)),
                         "confirmRestoreFiles" if restore else "confirmArchiveFiles")

    def open_editor(self, key, submit, name, confirm=None, info=None):
        dialog = Gtk.Window(transient_for=self, modal=True, destroy_with_parent=True,
                            title=self.labels[key], default_width=340)
        self.editor = dialog
        root = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_start=16, margin_end=16,
                       margin_top=16, margin_bottom=16)
        dialog.set_child(root)
        if confirm:
            root.append(Gtk.Label(label=self.labels[confirm], wrap=True, xalign=0))
            root.append(Gtk.Label(label=name, xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE, tooltip_text=name))
        else:
            if info:
                root.append(Gtk.Label(label=name, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR,
                                      max_width_chars=40, selectable=True))
            title = (info or {}).get("title") or name
            dialog.field = Gtk.Entry(text=title, max_length=160 if info else 120, activates_default=True)
            label = self.labels["fileTitle" if info else "folderName"]
            root.append(Gtk.Label(label=label, mnemonic_widget=dialog.field, xalign=0))
            root.append(dialog.field)
            if info:
                dialog.description = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, accepts_tab=False,
                                                  top_margin=6, bottom_margin=6, left_margin=8, right_margin=8)
                dialog.description.get_buffer().set_text(info.get("description") or "")
                root.append(Gtk.Label(label=self.labels["fileDescription"], xalign=0, mnemonic_widget=dialog.description))
                root.append(Gtk.ScrolledWindow(child=dialog.description, min_content_height=104, has_frame=True,
                                               hscrollbar_policy=Gtk.PolicyType.NEVER, vexpand=True))
        dialog.error = Gtk.Label(xalign=0, wrap=True, visible=False)
        root.append(dialog.error)

        def apply():
            if self.pending:
                return
            dialog.confirm.grab_focus()
            submit(dialog)

        def dismiss(*_):
            if self.pending:
                return True
            self.editor = None
            return False

        dialog.connect("close-request", dismiss)
        actions = Gtk.Box(spacing=8, halign=Gtk.Align.END)
        dialog.cancel = self.button("cancel", dialog.close)
        dialog.confirm = self.button(key if confirm else "save", apply)
        destructive = key in ("deleteFolder", "deleteFile")
        dialog.confirm.add_css_class("destructive-action" if destructive else "suggested-action")
        actions.append(dialog.cancel)
        actions.append(dialog.confirm)
        root.append(actions)
        dialog.set_default_widget(dialog.cancel if confirm else dialog.confirm)
        dialog.set_focus(dialog.cancel if confirm else dialog.field)
        dialog.present()

    def run(self, request, notice=None, path=None):
        if self.pending or self.closed:
            return
        self.pending = threading.Event()
        self.controls()
        if self.editor:
            self.editor.get_child().set_sensitive(False)
        self.status_line.remove_css_class("file-empty")
        self.status_icon.set_visible(False)
        self.status.set_text(self.labels["busy"])
        task = self.worker.submit(self.engine.execute, request, self.pending, path)
        task.add_done_callback(lambda future: GLib.idle_add(self.finish, future, request, notice))

    def finish(self, future, request, notice):
        if self.closed:
            return False
        self.pending = None
        try:
            result = future.result()
        except (ValueError, OSError):
            result = {"error": "storageUnavailable"}
        if request["operation"] == "browseFolder" and self.last != self.criteria():
            self.restore_ids = ()
            self.load(1)
            return False
        if result.get("error") or not 200 <= result.get("status", 0) < 300:
            error = self.labels.get(result.get("error"), self.labels["storageUnavailable"])
            self.status.set_text(error)
            self.restore_ids = ()
            if self.editor:
                self.editor.get_child().set_sensitive(True)
                self.editor.error.set_text(error)
                self.editor.error.set_visible(True)
                if result.get("error") == "fileDescriptionInvalid" and hasattr(self.editor, "description"):
                    self.editor.description.grab_focus()
                elif hasattr(self.editor, "field"):
                    self.editor.field.grab_focus()
        elif request["operation"] in ("browseFolder", "documentVersions"):
            if not result["data"] and request["page"] > 1:
                self.load(request["page"] - 1, notice)
                return False
            self.ready = True
            self.page = request["page"]
            if not self.version_source:
                self.path = result["folderPath"]
                self.update_trail()
            self.clear()
            for item in result["data"]:
                self.add_row(item)
            self.rows.set_visible(bool(result["data"]))
            self.prev.set_sensitive(self.page > 1)
            self.next.set_sensitive(result["hasNext"])
            self.page_number.set_text(str(self.page))
            self.nav.set_visible(self.page > 1 or result["hasNext"])
            self.scroll.get_vadjustment().set_value(0)
            if self.restore_ids:
                if any(row.record["id"] in self.restore_ids for row in self.rows):
                    self.select.set_active(True)
                self.restore_ids = ()
            empty = "emptyArchivedFiles" if self.archived else "emptyFolder"
            if self.term or (not self.moving and self.format.get_selected()):
                empty = "noFolderResults"
            elif self.moving:
                empty = "noSubfolders"
            if not result["data"] and not notice:
                self.status_line.add_css_class("file-empty")
                self.status_icon.set_visible(True)
            message = notice or (empty if not result["data"] else None)
            self.status.set_text(self.labels[message] if message else "")
            if self.version_source and self.page == 1:
                self.tools.set_sensitive(True)
                self.up.grab_focus()
        elif request["operation"] == "openDocument":
            opened = preview_document(self, result, request["id"])
            self.status.set_text("" if opened else self.labels["fileUnavailable"])
        elif request["operation"] == "exportDocument":
            self.status.set_text("")
            save_copy(self, self.status, result["data"][0]["file"])
        else:
            if self.editor:
                self.editor.close()
            if request["operation"] == "updateDocumentInfo":
                self.open_folder(self.folder, self.page, self.term, notice)
                return False
            if request["operation"] in ("addDocument", "replaceDocument") and self.last["format"]:
                mime = result["data"][0]["mimeType"]
                if self.last["format"] != ("pdf" if mime == "application/pdf" else "image"):
                    # The normal post-save load must keep its notice and run only once.
                    self.resetting = True
                    self.format.set_selected(0)
                    self.resetting = False
            folder = self.folder
            if notice in ("fileMoved", "filesMoved"):
                self.moving = None
            elif notice == "folderCreated" and self.moving:
                folder = result["data"][0]["id"]
            self.open_folder(folder, notice=notice)
            return False
        self.controls()
        return False

    def file_menu(self, row):
        item = row.record
        menu = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
        popover = Gtk.Popover(child=menu)
        label = self.labels["fileActions"] + " · " + self.file_label(item)
        row.menu = Gtk.MenuButton(child=icon("more"), popover=popover, tooltip_text=label)
        row.menu.update_property([Gtk.AccessibleProperty.LABEL], [label])

        def action(key, symbol, callback):
            def activate():
                popover.popdown()
                callback(item)
            button = self.button(key, activate, symbol, text=True)
            button.add_css_class("flat")
            menu.append(button)
            return button

        row.edit = action("editFileInfo", "edit", self.edit_info)
        row.versions = action("fileVersions", "clock", self.show_versions)
        if self.archived:
            row.delete = action("deleteFile", "trash", self.delete_file)
            row.delete.add_css_class("error")
        else:
            row.replace = action("replaceFile", "refresh", self.pick)
        row.details.append(row.menu)

    def add_folder(self, row, box):
        item = row.record
        name = item["name"]
        content = Gtk.Box(spacing=12)
        content.append(icon("folder", 22))
        content.append(short_label(name, "heading"))
        content.append(icon("chevronRight", 14))
        row.open = Gtk.Button(child=content, hexpand=True, css_classes=["flat", "accent"])
        row.open.set_sensitive(not self.moving or not self.moving.item or item["id"] != self.moving.item["id"])
        row.open.connect("clicked", lambda _: self.open_folder(item["id"]))
        box.append(row.open)
        if self.moving:
            return
        row.move = self.button("moveFile", lambda: self.start_move(item), "folder", name)
        row.rename = self.button("renameFolder", lambda: self.edit_folder(item), "edit", name)
        row.delete = self.button("deleteFolder", lambda: self.edit_folder(item, True), "trash", name)
        row.delete.add_css_class("error")
        for button in (row.move, row.rename, row.delete):
            box.append(button)

    def file_preview(self, row, label):
        item = row.record
        if frame := item.get("preview"):
            image = Gtk.Picture(paintable=texture(frame), alternative_text=label, can_shrink=True)
            if hasattr(Gtk, "ContentFit"):
                image.set_content_fit(Gtk.ContentFit.COVER)
        else:
            image = icon("pdf" if item["mimeType"] == "application/pdf" else "image", 26)
        tile = Gtk.Overlay(width_request=64, height_request=52, overflow=Gtk.Overflow.HIDDEN,
                           css_classes=["card-cover"])
        tile.add_overlay(image)
        hint = self.labels["filePreview"] + " · " + label
        row.zoom = Gtk.Button(child=tile, tooltip_text=hint, valign=Gtk.Align.CENTER, css_classes=["flat"])
        row.zoom.update_property([Gtk.AccessibleProperty.LABEL], [hint])
        row.zoom.connect("clicked", lambda _: self.run(dict(operation="openDocument", id=item["id"])))
        row.set_activatable(True)
        return row.zoom

    def add_document(self, row, box):
        item = row.record
        name = item["name"]
        label = self.file_label(item)
        if not self.version_source:
            row.check = Gtk.CheckButton(visible=False)
            row.check.update_property([Gtk.AccessibleProperty.LABEL], [label])
            row.check.connect("toggled", self.update_count)
            box.append(row.check)
        box.append(self.file_preview(row, label))
        info = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, hexpand=True, valign=Gtk.Align.CENTER)
        box.append(info)
        title = item.get("title") or name
        heading = short_label(title, "heading")
        heading.set_ellipsize(Pango.EllipsizeMode.MIDDLE)
        info.append(heading)
        summary = " ".join((item.get("description") or "").split())
        subtitle = " · ".join(filter(None, (name if title != name else "", summary)))
        if subtitle:
            info.append(short_label(subtitle, "dim-label"))
        metadata = Gtk.Box(spacing=8)
        info.append(metadata)
        file_type = item["mimeType"].split("/")[-1].upper()
        metadata.append(Gtk.Label(label=file_type, css_classes=["caption", "accent", "file-type"]))
        metadata.append(Gtk.Label(label=file_size(self.labels, item["byteCount"]), css_classes=["caption"]))
        if stamp := card_time(item["createdAt"]):
            metadata.append(icon("calendar", 13))
            metadata.append(Gtk.Label(label=display_date(stamp, "%x %H:%M"), css_classes=["caption", "dim-label"]))
        if self.version_source or item["version"] > 1:
            version = f'{self.labels["fileVersion"]} {item["version"]}'
            if self.version_source and item["id"] == self.version_source["id"]:
                version += " · " + self.labels["currentVersion"]
            metadata.append(short_label(version, "caption", "accent"))
            label += " · " + version
        row.details = Gtk.Box(spacing=8, valign=Gtk.Align.CENTER)
        box.append(row.details)
        row.export = self.button("export", lambda: self.run(dict(operation="exportDocument", id=item["id"])),
                                 "download", label)
        row.export.set_tooltip_text(row.export.get_tooltip_text() + "\n" + self.labels["exportHint"])
        row.details.append(row.export)
        if not self.version_source:
            row.move = self.button("moveFile", lambda: self.start_move(item), "folder", label)
            row.details.append(row.move)
            self.file_menu(row)

    def add_row(self, item):
        row = Gtk.ListBoxRow(activatable=False)
        row.record = item
        box = Gtk.Box(spacing=8, margin_top=8, margin_bottom=8, margin_start=8, margin_end=12)
        row.set_child(box)
        if item["operation"] == "folder":
            self.add_folder(row, box)
        else:
            self.add_document(row, box)
        self.rows.append(row)

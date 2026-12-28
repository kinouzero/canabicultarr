"""Notify through the desktop session while the local application is running."""

import threading
from collections import deque
from time import time_ns

from gi.repository import Gio, GLib

RETRY_SECONDS = (15, 30, 60)
SERVICE = "org.freedesktop.Notifications"
PATH = "/org/freedesktop/Notifications"


def now_ms():
    return time_ns() // 1_000_000


class ReminderAlerts:
    def __init__(self, owner):
        self.owner = owner
        self.preference = owner.engine.directory / "local-reminders"
        self.enabled = self.preference.is_file()
        self.pending = self.timer = None
        self.notification_revision = 0
        self.subscription = None
        # Some daemons never announce dismissed banners.
        self.notification_ids = deque(maxlen=20)
        self.read_failures = 0
        self.deadline = None
        self.problem = None
        self.hint = None
        self.refresh()

    def set_enabled(self, value):
        try:
            if value:
                self.preference.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                self.preference.touch(mode=0o600)
            else:
                self.preference.unlink(missing_ok=True)
        except OSError:
            self.message("modeWriteError")
            return
        self.enabled = value
        self.notification_revision += 1
        self.disconnect_actions()
        self.read_failures = 0
        self.message(None)
        self.refresh()

    def message(self, key):
        self.problem = key
        if self.hint is not None:
            self.hint.set_text(self.owner.labels[key or "localAlertsDesktop"])

    def stop(self):
        if self.timer:
            GLib.source_remove(self.timer)
            self.timer = None
        if self.pending:
            self.pending.set()
            self.pending = None
        self.deadline = None

    def refresh(self):
        # A save may interrupt a timer or another read just after the deadline.
        start = now_ms() + 1
        if self.deadline is not None:
            start = min(self.deadline, start)
        self.stop()
        if not self.enabled or self.owner.closed:
            return
        self.deadline = start
        token = self.pending = threading.Event()
        request = {"operation": "listAgenda", "from": start, "notificationsOnly": True}
        job = self.owner.worker.submit(self.owner.engine.execute, request, token)
        job.add_done_callback(lambda future: GLib.idle_add(self.loaded, token, future))

    def loaded(self, token, future):
        if token is not self.pending:
            return False
        self.pending = None
        try:
            reply = future.result()
        except (OSError, ValueError):
            reply = {"error": "storageUnavailable"}
        if error := reply.get("error"):
            self.message("localAlertsError")
            if error == "storageUnavailable" and self.read_failures < len(RETRY_SECONDS):
                delay = RETRY_SECONDS[self.read_failures]
                self.read_failures += 1
                self.timer = GLib.timeout_add_seconds(delay, self.tick)
            return False
        if self.read_failures:
            self.read_failures = 0
            self.message(None)
        tasks = reply["data"]
        now = now_ms()
        self.deadline = next((task["dueAt"] for task in tasks if task["dueAt"] > now), None)
        if self.deadline is None and reply.get("hasNext"):
            # Read past the whole due group on the next tick, regardless of its size.
            self.deadline = now + 1
        if self.deadline is not None:
            self.timer = GLib.timeout_add_seconds(15, self.tick)
        if tasks and tasks[0]["dueAt"] <= now:
            self.notify()
        return False

    def tick(self):
        if not self.read_failures and now_ms() < self.deadline:
            return True
        # Recheck the pending queue after sleep or a concurrent completion.
        self.timer = None
        self.refresh()
        return False

    def notify(self):
        self.notification_revision += 1
        bus = self.owner.get_application().get_dbus_connection()
        if bus is None:
            self.message("localAlertsError")
            return
        # The unpacked preview has no installed .desktop entry. Use the session notification service.
        title = self.owner.labels["agenda"]
        values = ("Canabicultarr", 0, "", title, self.owner.labels["localAlertBody"], ["default", title], {}, -1)
        request = Gio.DBusMessage.new_method_call(SERVICE, PATH, SERVICE, "Notify")
        request.set_body(GLib.Variant("(susssasa{sv}i)", values))
        bus.send_message_with_reply(request, Gio.DBusSendMessageFlags.NONE, 3000, None, self.sent,
                                    self.notification_revision)

    def sent(self, bus, result, revision):
        try:
            reply = bus.send_message_with_reply_finish(result)
        except GLib.Error:
            reply = None
        if revision != self.notification_revision or self.owner.closed or not self.enabled:
            return
        if (not reply or reply.get_message_type() != Gio.DBusMessageType.METHOD_RETURN
                or reply.get_signature() != "u" or not reply.get_sender()):
            self.message("localAlertsError")
            return
        if not self.read_failures:
            self.message(None)
        # Notification IDs belong to one daemon and can be reused after a restart.
        sender = reply.get_sender()
        identifier, = reply.get_body().unpack()
        if not self.subscription or self.subscription[:2] != (bus, sender):
            self.disconnect_actions()
            subscription = bus.signal_subscribe(sender, SERVICE, None, PATH, None, Gio.DBusSignalFlags.NONE,
                                                self.received)
            self.subscription = (bus, sender, subscription)
        if identifier not in self.notification_ids:
            self.notification_ids.append(identifier)

    def received(self, bus, sender, path, interface, signal, params):
        if not self.subscription or self.subscription[:2] != (bus, sender) or self.owner.closed:
            return
        if signal == "ActionInvoked" and params.get_type_string() == "(us)":
            identifier, action = params.unpack()
            if action != "default":
                return
        elif signal == "NotificationClosed" and params.get_type_string() == "(uu)":
            identifier, _ = params.unpack()
        else:
            return
        if identifier in self.notification_ids:
            self.notification_ids.remove(identifier)
            if signal == "ActionInvoked":
                self.owner.present_agenda()

    def disconnect_actions(self):
        if self.subscription:
            bus, _, subscription = self.subscription
            bus.signal_unsubscribe(subscription)
            self.subscription = None
        self.notification_ids.clear()

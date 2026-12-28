"""Own the HTTPS helper for the lifetime of the local profile window."""

import fcntl
import json
import select
import subprocess
import threading
from ipaddress import IPv4Address
from pathlib import Path

from gi.repository import GLib

ROOT = Path(__file__).resolve().parents[1]
HELPER = ROOT / "desktop-lan"
if not HELPER.is_file():
    HELPER = ROOT / "build" / "desktop-lan"


def addresses():
    reply = subprocess.run([HELPER, "addresses"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                           check=True, timeout=5)
    return [str(IPv4Address(value)) for value in json.loads(reply.stdout)]


class SharingServer:
    def __init__(self, engine, worker, stopped):
        self.engine = engine
        self.worker = worker
        self.stopped = stopped
        self.child = None
        self.site = self.origin = self.authority = None
        self.owner = None

    def manage(self, site_id, operation, **body):
        request = json.dumps(dict(operation=operation, body=body), ensure_ascii=False).encode()
        return json.loads(self.engine.shared_site(site_id, True, request))

    def start(self, site, address, port):
        if self.child or not 1024 <= port <= 65535 or address not in addresses():
            return "sharingInvalid"
        root = self.engine.directory
        network = root / "network"
        network.mkdir(mode=0o700, exist_ok=True)
        owner = (root / "network.lock").open("a")
        try:
            fcntl.flock(owner, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            owner.close()
            return "sharingOwned"

        self.owner = owner
        try:
            reset = self.manage(site[1], "cancel")
            if reset["status"] != 200:
                return reset.get("error", "storageUnavailable")
            endpoint = f"{address}:{port}"
            folder = network / address
            child = subprocess.Popen([HELPER, "profile", endpoint, folder], stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            self.child = child
            if not select.select([child.stdout], [], [], 15)[0]:
                return "sharingFailed"
            if child.stdout.readline(32).strip() != b"READY":
                return {b"listenFailed": "sharingPortBusy", b"certificateFailed": "sharingCertificateError"}.get(
                    child.stderr.readline(64).strip(), "sharingFailed")
            self.origin = "https://" + endpoint
            self.authority = folder / "trust.cer"
            self.site = site
            threading.Thread(target=self._serve, args=(child, site[1]), daemon=True).start()
        finally:
            if self.site is None:
                self.stop()

    def _serve(self, child, site_id):
        # Mobile requests use the same serial worker as local edits, never a site or role from the wire.
        try:
            while child is self.child:
                line = child.stdout.readline(65537)
                if not line.endswith(b"\n"):
                    break
                result = self.worker.submit(self._reply, child, site_id, line).result(timeout=15)
                if child is not self.child:
                    break
                child.stdin.write(result + b"\n")
                child.stdin.flush()
        except (OSError, RuntimeError, ValueError):
            pass  # The main window receives the failure below unless it requested the stop.
        finally:
            GLib.idle_add(self._exited, child)

    def _reply(self, child, site_id, line):
        if child is not self.child:
            raise OSError("Sharing stopped")
        return self.engine.shared_site(site_id, False, line)

    def _exited(self, child):
        if self.child is child:
            self.stop()
            self.stopped()
        return False

    def stop(self):
        child, self.child = self.child, None
        self.site = self.origin = self.authority = None
        try:
            if child:
                with child:
                    child.terminate()
                    try:
                        child.wait(timeout=1)
                    except subprocess.TimeoutExpired:
                        child.kill()
        finally:
            if self.owner:
                self.owner.close()
                self.owner = None

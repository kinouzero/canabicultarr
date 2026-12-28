"""Two cold-started native clients sharing one disposable Docker account."""

import json
import subprocess
import sys
import time
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import uuid4

from docker_gateway import gateway, web_account


def exercise(server, first, second, credentials, *, reinstall=True):
    account = web_account(server, credentials)

    def pair(client):
        code = account("POST", "account/mobile-devices/native-pairing", {})["code"]
        client.pair(server.origin + "/#native-pairing=" + code)

    pair(first)
    device, = account("GET", "account/mobile-devices")
    pair(second)
    if reinstall:
        for client, expected in ((first, 1), (second, 0)):
            client.run("workspace")
            pins = account("GET", "account/ui-preferences").get("measurements:pins", [])
            assert len(pins) == expected, "The web account did not reflect the mobile favorite change"
        print("Web preferences confirmed favorite changes from both mobile clients.", flush=True)

    server.offline = True
    first.run("queue")
    if reinstall:
        first.update()
    first.run("reopen")
    server.offline = False
    second.run("receipt")
    first.run("conflict")
    if len(server.writes) != 2 or server.writes[-1][1] != 409:
        raise AssertionError("Expected a single, blocked offline issue")

    server.lose_receipt = True
    first.run("confirm")
    if server.lose_receipt:
        raise AssertionError("The server did not commit the confirmed issue")
    time.sleep(31)  # Wait for the production retry interval before another cold launch.
    first.run("synced")
    if len(server.writes) != 4 or any(
        key != server.writes[1][0] or not 200 <= status < 300 for key, status in server.writes[2:]
    ):
        raise AssertionError("The client did not replay the same issue exactly once")

    # Revoke while two new edits are still on the device. Never send or discard them silently.
    server.offline = True
    first.run("queue")
    server.offline = False
    account("DELETE", "account/mobile-devices/" + device["id"])
    first.run("revoked")
    second.run("disconnect")
    if len(server.writes) != 4:
        raise AssertionError("Revoked client sent another stock change")


class Desktop:
    def __init__(self, executable):
        self.executable = executable
        self.profile = str(uuid4())

    def pair(self, link):
        self.run("pair", link)

    def run(self, step, link=""):
        # Never pass the pairing link in the command line or the process environment.
        subprocess.run([self.executable, "--sync", self.profile, step], input=link, text=True,
                       check=True, timeout=120)
        print(f"Desktop passed {step}", flush=True)


def docker_test(platform, container, runner=None, tls=None):
    command = ["docker", "exec", "-u", "www-data", container]
    with TemporaryDirectory() as work, ExitStack() as stack:
        folder = Path(tls or work)
        cert, key = folder / "loopback.pem", folder / "loopback.key"
        if not runner:
            for path in (cert, key):
                path.write_bytes(subprocess.check_output([*command, "cat", "/tmp/" + path.name]))
            key.chmod(0o600)
        server = stack.enter_context(gateway(cert, key, container))
        if runner:
            first, second = Desktop(runner), Desktop(runner)
            for client in (first, second):
                stack.callback(client.run, "cleanup")
        else:
            first, second = stack.enter_context(platform.clients(Path(work), cert, server.server_port))
        seed = [*command, "php", "/tmp/fixture.php", "seed"]
        if not runner:
            seed.append("monitoring")
        credentials = json.loads(subprocess.check_output(seed))
        exercise(server, first, second, credentials, reinstall=not runner)
        subprocess.run([*command, "php", "/tmp/fixture.php", "check"], check=True)
    print("Docker verified the final balance and exactly three movements.")


if __name__ == "__main__":
    if sys.argv[1] == "--apple":
        import apple_simulator as platform
    elif sys.argv[1] == "--android":
        import android_emulator as platform
    elif sys.argv[1] == "--desktop":
        platform = None
    else:
        raise SystemExit("Expected --apple, --android or --desktop")
    docker_test(platform, *sys.argv[2:])

"""Run the native smoke app only on freshly created iOS simulators."""

import json
import os
import plistlib
import shutil
import subprocess
import sys
import time
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory


def simctl(*args, env=None, timeout=90):
    return subprocess.check_output(["xcrun", "simctl", *args], env=env, text=True, timeout=timeout).strip()


def device_type(family):
    for runtime in reversed(json.loads(simctl("list", "runtimes", "-j"))["runtimes"]):
        if not runtime["isAvailable"] or not runtime["name"].startswith("iOS "):
            continue
        if int(runtime["version"].split(".")[0]) < 17:
            continue
        for model in runtime.get("supportedDeviceTypes", []):
            if model["name"].startswith(family):
                return model["identifier"], runtime["identifier"]
    raise SystemExit(f"Install an iOS 17 or newer simulator runtime supporting {family} in Xcode.")


def info(app):
    return plistlib.loads((app / "Info.plist").read_bytes())


class Client:
    def __init__(self, device, family, app):
        self.device = device
        self.family = family
        self.app = app
        self.bundle = info(app)["CFBundleIdentifier"]

    def update(self):
        with TemporaryDirectory() as directory:
            candidate = shutil.copytree(self.app, Path(directory) / self.app.name)
            revision = int(info(self.app)["CFBundleVersion"]) + 1
            subprocess.run(["plutil", "-replace", "CFBundleVersion", "-string", str(revision),
                            candidate / "Info.plist"], check=True)
            subprocess.run(["codesign", "--force", "-s", "-", candidate], check=True)
            self.install(candidate)

    def install(self, app):
        subprocess.run(["codesign", "--verify", "--strict", app], check=True)
        simctl("install", self.device, app)
        installed = Path(simctl("get_app_container", self.device, self.bundle, "app"))
        if info(installed)["CFBundleVersion"] != info(app)["CFBundleVersion"]:
            raise AssertionError("Unexpected installed revision")
        self.documents = Path(simctl("get_app_container", self.device, self.bundle, "data")) / "Documents"

    def pair(self, link, step="pair"):
        (self.documents / "pairing").write_text(link)
        self.run(step)

    def run(self, step, standalone=False):
        env = os.environ.copy()
        if standalone:
            env.pop("SIMCTL_CHILD_CANA_SYNC_STEP", None)
        else:
            env["SIMCTL_CHILD_CANA_SYNC_STEP"] = step
        result = self.documents / "smoke-result"
        result.unlink(missing_ok=True)
        # A cold launch on hosted simulators can take longer than the app checks themselves.
        simctl("launch", self.device, self.bundle, env=env, timeout=240)
        try:
            deadline = time.monotonic() + 60
            while not result.exists() and time.monotonic() < deadline:
                time.sleep(0.2)
            message = result.read_text() if result.exists() else "timeout"
            if message != (step if standalone else "ok"):
                raise AssertionError(f"{self.family} failed at {step}: {message}")
            print(f"{self.family} passed {step}", flush=True)
        finally:
            simctl("terminate", self.device, self.bundle)


@contextmanager
def simulator(family, app, cert=None):
    device = simctl("create", "Canabicultarr smoke", *device_type(family))
    try:
        simctl("bootstatus", device, "-b", timeout=360)
        if cert:
            simctl("keychain", device, "add-root-cert", cert)
        client = Client(device, family, app)
        client.install(app)
        yield client
    finally:
        simctl("delete", device)


def build():
    native = Path(__file__).resolve().parents[1]
    return native / subprocess.check_output(
        ["./apple/build.sh", "iphonesimulator", "--smoke"], cwd=native, text=True,
    ).strip()


@contextmanager
def clients(_work, cert, _port):
    app = build()
    with simulator("iPhone", app, cert) as phone, simulator("iPad", app, cert) as tablet:
        yield phone, tablet


if __name__ == "__main__":
    with simulator(sys.argv[1], build()) as client:
        client.run("saved", standalone=True)
        client.update()
        client.run("restored", standalone=True)
        if len(sys.argv) > 2:
            from phone_sharing import exercise_apple, prepare

            runner = Path(sys.argv[2]).resolve(strict=True)
            with TemporaryDirectory() as folder:
                work = Path(folder).resolve()
                cert, port = prepare(work)
                simctl("keychain", client.device, "add-root-cert", cert)
                exercise_apple(runner, work, port, client)

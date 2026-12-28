"""Check a fresh signed Android install and, when supplied, an in-place upgrade."""

import argparse
import json
import re
import secrets
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

from android_emulator import APP, NATIVE, SDK, emulator, tap, wait_for


def identity(apk, allow_debug):
    tools = SDK / "build-tools/36.0.0"
    certs = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", apk],
                                    text=True, timeout=90)
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", certs, re.M)
    if len(signers) != 1:
        raise ValueError("Expected one APK signer")
    manifest = subprocess.check_output([tools / "aapt", "dump", "badging", apk], text=True, timeout=30)
    package = re.match(r"package: name='([^']+)' versionCode='(\d*)'", manifest)
    if not package or package[1] != APP:
        raise ValueError("Unexpected Android package")
    debug = "application-debuggable" in manifest.splitlines() or "CN=Android Debug" in certs
    if debug and not allow_debug:
        raise ValueError("Refusing a debug APK without --allow-debug")
    # The first debug prototype did not declare a version code.
    return int(package[2] or 0), signers[0]


def launch(device):
    device.adb("shell", "am", "force-stop", APP)
    device.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")


def create_site(device, name, *, fresh):
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))

    def field(node):
        return node.get("class") == "android.widget.EditText"

    first = wait_for(device, lambda node: node.get("text") == labels["modeLocal"] or (not fresh and field(node)))
    if not field(first):
        tap(device, first)
        first = wait_for(device, field)
    tap(device, first)
    wait_for(device, lambda node: field(node) and node.get("focused") == "true")
    device.adb("shell", "input", "text", name)
    wait_for(device, lambda node: field(node) and node.get("text") == name)
    tap(device, wait_for(device, lambda node: node.get("text") == labels["create"]))


def check_offline_site(candidate, version, previous=None):
    with TemporaryDirectory() as directory:
        work = Path(directory)
        (work / "avds").mkdir()
        with emulator(work, instrumented=False) as device:
            device.adb("shell", "wm", "dismiss-keyguard")
            device.adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
            if device.adb("shell", "settings", "get", "global", "airplane_mode_on") != "1":
                raise AssertionError("Android did not enable airplane mode")
            device.adb("install", previous or candidate)
            name = "review" + secrets.token_hex(4)
            launch(device)
            create_site(device, name, fresh=previous is None)

            def saved(node):
                return node.get("class") == "android.widget.TextView" and node.get("text") == name

            wait_for(device, saved)
            if previous is not None:
                device.adb("shell", "am", "force-stop", APP)
                device.update(candidate, version)
            for _ in range(2):
                launch(device)
                wait_for(device, saved)


def check_upgrade(previous, candidate, allow_debug):
    new, signer = identity(candidate, allow_debug)
    if previous is not None:
        old, previous_signer = identity(previous, allow_debug)
        if signer != previous_signer:
            raise ValueError("APK signing certificates differ")
        if new <= old:
            raise ValueError("Candidate version code must increase")

    check_offline_site(candidate, new)
    print(f"Android clean install {new} passed: offline site and two cold launches", flush=True)
    if previous is not None:
        check_offline_site(candidate, new, previous)
        print(f"Android update {old} -> {new} passed: same signer, offline site and two cold launches")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("previous", type=Path, nargs="?", help="Also test an upgrade from this APK")
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--allow-debug", action="store_true", help="Allow local prototype builds")
    args = parser.parse_args()
    previous = args.previous.resolve(strict=True) if args.previous else None
    check_upgrade(previous, args.candidate.resolve(strict=True), args.allow_debug)

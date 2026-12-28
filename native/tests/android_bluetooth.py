"""Read a virtual GATT sensor in a disposable API 36 emulator without a physical radio."""
import json
import re
import select
import subprocess
import sys
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory

from android_emulator import APP, APKS, NATIVE, emulator, tap, wait_for, wait_for_screen


@contextmanager
def peripheral(port, *, invalid=False):
    # Keep Bumble's gRPC threads out of the process that launches adb.
    command = [sys.executable, "-B", str(NATIVE / "tests/ble_peripheral.py"), "--port", str(port)]
    if invalid:
        command.append("--invalid")
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as process:
        try:
            ready, _, _ = select.select([process.stdout], [], [], 15)
            if not ready or process.stdout.readline().strip() != "Virtual sensor ready":
                raise RuntimeError("The virtual sensor did not start")
            yield
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()


def check(device, port):
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))

    def find(key):
        return wait_for(device, lambda node: node.get("text") == labels[key])

    def click(key):
        tap(device, find(key))

    def bluetooth(enabled):
        device.adb("shell", "cmd", "bluetooth_manager", "enable" if enabled else "disable")
        state = "STATE_ON" if enabled else "STATE_OFF"
        device.adb("shell", "cmd", "bluetooth_manager", "wait-for-state:" + state)

    expected = {labels["temperature"]: "-1.23 °C", labels["air_humidity"]: "47.32 %", labels["battery"]: "87 %"}

    def read(error=None):
        click("bleRead")

        def sample(screen):
            texts = {" ".join(node.get("text", "").split()) for node in screen.iter("node")
                     if node.get("package") == APP}
            if error:
                if labels[error] not in texts:
                    return None
                if any(text.startswith(label + " ") for label in expected for text in texts):
                    raise AssertionError(f"Stale or partial readings after {error}")
            elif not all(f"{label} {value}" in texts for label, value in expected.items()):
                return None
            return True

        wait_for_screen(device, sample, f"Missing Bluetooth result: {error or 'valid readings'}")

    device.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
    click("modeLocal")
    click("bleOpen")
    click("bleScan")
    deny = wait_for(device, lambda node: node.get("resource-id", "").endswith(":id/permission_deny_button"),
                    "com.google.android.permissioncontroller")
    tap(device, deny)
    find("bleDenied")
    for permission in ("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN"):
        device.adb("shell", "pm", "grant", APP, "android.permission." + permission)
    bluetooth(False)
    click("bleScan")
    find("bleOff")
    bluetooth(True)
    click("bleScan")
    find("bleEmpty")
    print("Android BLE passed permission denial, radio off and empty scan", flush=True)

    with peripheral(port):
        click("bleScan")
        wait_for(device, lambda node: node.get("text", "").startswith("Lab 216 ·"))
        read()
    read("bleLost")
    with peripheral(port):
        read()
    with peripheral(port, invalid=True):
        read("bleInvalid")
    print("Android BLE passed discovery, read, disconnection, reconnection and invalid sample rejection")


def main():
    apk = APKS / "debug/android-debug.apk"
    if not apk.is_file():
        raise SystemExit("Build the debug APK first with ./gradlew :android:assembleDebug")
    with TemporaryDirectory() as directory:
        work = Path(directory)
        (work / "avds").mkdir()
        with emulator(work, instrumented=False, isolated_radio=True) as device:
            # Never fall back to another emulator's netsim server.
            config = (work / "netsim.ini").read_text(encoding="utf-8")
            match = re.search(r"^grpc\.port=(\d+)$", config, re.MULTILINE)
            if not match or not 1 <= int(match[1]) <= 65535:
                raise RuntimeError("Missing isolated netsim gRPC port")
            device.adb("install", apk)
            check(device, int(match[1]))


if __name__ == "__main__":
    main()

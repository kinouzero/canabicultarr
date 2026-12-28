"""Test Android upgrades, encrypted restores and optional Docker sync on disposable API 36 emulators."""

import argparse
import json
import os
import platform
import re
import secrets
import shutil
import socket
import sqlite3
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET
from contextlib import closing, contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory


APP = "app.canabicultarr.prototype"
NATIVE = Path(__file__).resolve().parents[1]
APKS = NATIVE / "android/build/outputs/apk"
SDK = Path(os.environ["ANDROID_HOME"])


def build(work):
    for revision in (1, 2):
        tasks = [":android:assembleDebug"]
        if revision == 1:
            tasks.append(":android:assembleDebugAndroidTest")
        subprocess.run(["./gradlew", "--console=plain", "--max-workers=4", *tasks,
                        f"-PnativeBuildNumber={revision}"], cwd=NATIVE, check=True, timeout=600)
        shutil.copyfile(APKS / "debug/android-debug.apk", work / f"{revision}.apk")


class Client:
    def __init__(self, serial, name, work):
        self.serial = serial
        self.name = name
        self.work = work

    def adb(self, *args, data=None, binary=False, timeout=90):
        command = [SDK / "platform-tools/adb", "-s", self.serial, *args]
        output = subprocess.check_output(command, input=data, timeout=timeout)
        return output if binary else output.decode().strip()

    def write(self, name, data):
        if name not in ("pairing", "loopback.pem", "passphrase", "standalone.cana", "profile-ids", "profile-v15.sqlite"):
            raise ValueError("Invalid fixture")
        self.adb("shell", "-T", "run-as", APP, "sh", "-c", f"'cat > files/{name}'", data=data)

    def boot(self):
        deadline = time.monotonic() + 180
        self.adb("wait-for-device", timeout=180)
        if self.adb("emu", "avd", "name").splitlines()[0] != self.name:
            raise RuntimeError("Unexpected emulator")
        while self.adb("shell", "getprop", "sys.boot_completed") != "1":
            if time.monotonic() >= deadline:
                raise TimeoutError("Android did not boot")
            time.sleep(1)

    def install(self, cert, port):
        if port is not None:
            self.adb("reverse", f"tcp:{port}", f"tcp:{port}")
        self.adb("install", self.work / "1.apk")
        self.adb("install", APKS / "androidTest/debug/android-debug-androidTest.apk")
        self.adb("shell", "run-as", APP, "mkdir", "-p", "files")
        if cert is not None:
            self.write("loopback.pem", cert.read_bytes())

    def update(self, candidate=None, version=2):
        self.adb("install", "-r", candidate or self.work / "2.apk")
        if f"versionCode={version}" not in self.adb("shell", "dumpsys", "package", APP).split():
            raise AssertionError("Android did not install the upgrade")

    def pair(self, link, step="pair"):
        self.write("pairing", link.encode())
        self.run(step)

    def run(self, step):
        self.adb("shell", "am", "force-stop", APP)
        output = self.adb("shell", "am", "instrument", "-w", "-e", "step", step, f"{APP}.test/{APP}.ServerSync")
        status = next((line for line in output.splitlines() if line.startswith("INSTRUMENTATION_RESULT: sync=")), "")
        if status != "INSTRUMENTATION_RESULT: sync=ok" or "INSTRUMENTATION_CODE: -1" not in output:
            raise AssertionError(f"Android failed at {step}: {status or 'instrumentation did not finish'}")
        print(f"Android passed {step}", flush=True)


@contextmanager
def emulator(work, cert=None, port=None, *, instrumented=True, isolated_radio=False):
    name = "cana-" + uuid.uuid4().hex
    abi = "arm64-v8a" if platform.machine() in ("arm64", "aarch64") else "x86_64"
    env = dict(os.environ, ANDROID_AVD_HOME=str(work / "avds"))
    if isolated_radio:
        # Keep netsim discovery separate from any other emulator on this host.
        env.update(TMPDIR=str(work), XDG_RUNTIME_DIR=str(work))
    subprocess.run([SDK / "cmdline-tools/latest/bin/avdmanager", "create", "avd", "--name", name,
                    "--package", f"system-images;android-36;google_apis;{abi}"],
                   input=b"no\n", env=env, stdout=subprocess.DEVNULL, timeout=90, check=True)
    # Let the emulator allocate a free console port. Never address a user's default device.
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        listener.settimeout(45)
        command = [SDK / "emulator/emulator", "-avd", name, "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot",
                   "-cores", "2", "-gpu", "software", "-report-console", f"tcp:{listener.getsockname()[1]}"]
        with subprocess.Popen(command, env=env, stdout=subprocess.DEVNULL) as process:
            try:
                connection, _ = listener.accept()
                with connection:
                    connection.settimeout(5)
                    serial = f"emulator-{int(connection.recv(16))}"
                device = Client(serial, name, work)
                device.boot()
                if instrumented:
                    device.install(cert, port)
                yield device
            finally:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)


def backup(device):
    password = secrets.token_urlsafe(24).encode()
    device.write("passphrase", password)
    device.run("backup")
    files = {"passphrase": password}
    for name in ("standalone.cana", "profile-ids"):
        files[name] = device.adb("exec-out", "run-as", APP, "cat", f"files/{name}", binary=True)
    return files


def restore(device, files, via_ios=False):
    for name, data in files.items():
        device.write(name, data)
    device.run("restore-ios" if via_ios else "restore")
    device.run("restored-ios" if via_ios else "restored")


@contextmanager
def clients(work, cert, port):
    build(work)
    (work / "avds").mkdir()
    with emulator(work, cert, port) as first, emulator(work, cert, port) as second:
        restore(second, backup(first))
        yield first, second


def round_trip_ios(files, family):
    import apple_simulator

    with apple_simulator.simulator(family, apple_simulator.build()) as phone:
        for name, data in files.items():
            (phone.documents / name).write_bytes(data)
        replacement = ("Été-🌳-" + secrets.token_urlsafe(24)).encode()
        (phone.documents / "replacement").write_bytes(replacement)
        phone.run("android-backup")
        return {**files, "standalone.cana": (phone.documents / "returned.cana").read_bytes(),
                "passphrase": replacement}


def legacy_profile(work):
    # Both APKs use today's engine. Build the previous schema from the original migrations.
    migrations = NATIVE / "engine/src/commonMain/sqldelight/app/canabicultarr/db"
    path = work / "profile-v15.sqlite"
    with closing(sqlite3.connect(path)) as database:
        for version in range(15):
            database.executescript((migrations / f"{version}.sqm").read_text(encoding="utf-8"))
        database.execute("PRAGMA user_version=15")
        database.execute("INSERT INTO site VALUES (?, 'Legacy', 'legacy', '2026-01-01T00:00:00Z')",
                         (str(uuid.uuid4()),))
        database.execute("""INSERT INTO care_upload
            (operation_id, scope, plant_id, version, created_at, byte_count, payload, document_id)
            VALUES ('queued', 'test', 'plant', 1, 2, 1, X'0123', 'receipt')""")
        database.commit()
    return path.read_bytes()


def wait_for(device, match, package=APP):
    def find(screen):
        return next((node for node in screen.iter("node") if node.get("package") == package
                     and node.get("enabled") == "true" and match(node)), None)

    return wait_for_screen(device, find, f"Expected UI element not found in {package}")


def wait_for_screen(device, match, failure):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        # A failed dump must never reuse the previous screen after an app restart.
        path = f"/sdcard/screen-{time.monotonic_ns()}.xml"
        if path not in device.adb("shell", "uiautomator", "dump", path):
            time.sleep(0.5)
            continue
        xml = device.adb("exec-out", "cat", path)
        if not xml:
            # The activity may be recreated between the dump and the read.
            time.sleep(0.5)
            continue
        screen = ET.fromstring(xml)
        result = match(screen)
        if result is not None:
            return result
        time.sleep(0.5)
    raise AssertionError(failure)


def tap(device, node):
    left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
    device.adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def background_alert(device):
    device.adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
    device.adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
    device.run("alerts-background")
    # Force-stop would also cancel the scheduled alarm. Let the OS restart the receiver.
    device.adb("shell", "am", "kill", APP)
    if device.adb("shell", f"pidof {APP} || true"):
        raise AssertionError("The scheduled reminder needs a cold start")

    def notice_count():
        return device.adb("shell", "cmd", "notification", "list").count(f"|{APP}|")

    deadline = time.monotonic() + 120
    while not notice_count():
        if time.monotonic() >= deadline:
            raise TimeoutError("Android did not deliver the scheduled notification")
        time.sleep(1)
    device.adb("shell", "cmd", "statusbar", "expand-notifications")
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))
    notice = wait_for(device, lambda node: node.get("text") == labels["localAlertBody"], "com.android.systemui")
    if notice_count() != 1:
        raise AssertionError("Duplicate reminder notification")
    tap(device, notice)
    wait_for(device, lambda node: node.get("text") == "Private task")
    if notice_count():
        raise AssertionError("The opened notification is still present")
    print("Android passed offline background reminder and schedule opening", flush=True)


def check_connected_tools(device):
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))

    def choose(key):
        tap(device, wait_for(device, lambda node: node.get("text") == labels[key]))

    device.adb("shell", "wm", "dismiss-keyguard")
    device.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
    try:
        choose("server")
        choose("loginMode")
        # Wait for the password form to replace the QR input and for the IME to target the address.
        wait_for(device, lambda node: node.get("text") == labels["origin"])
        tap(device, wait_for(device, lambda node: node.get("class") == "android.widget.EditText"))
        wait_for(device, lambda node: node.get("class") == "android.widget.EditText" and node.get("focused") == "true")
        device.adb("shell", "input", "text", "preview.invalid")
        wait_for(device, lambda node: "preview.invalid" in node.get("text", ""))
        device.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        choose("nativeTools")
        choose("lightTool")

        def light_panel(root):
            text = {node.get("text") for node in root.iter("node") if node.get("package") == APP}
            if labels["ambientLightHint"] not in text or labels["ambientLightLux"] not in text:
                return None
            if labels["pickImage"] in text or labels["startCamera"] in text:
                raise AssertionError("The light tool offered an image source")
            return text

        visible = wait_for_screen(device, light_panel, "Ambient light panel is missing")
        if labels["ambientLightUnavailable"] not in visible:
            # This client is always a disposable AVD. Drive its actual SensorManager callbacks.
            device.adb("emu", "sensor", "set", "light", "317")
            wait_for(device, lambda node: node.get("text") == "317")
            print("Android rendered 317 lux from the virtual light sensor", flush=True)
        else:
            print("Android correctly reported no accessible light sensor", flush=True)
        choose("trichomeTool")
        wait_for(device, lambda node: node.get("text") == labels["pickImage"])
        choose("lightTool")
        wait_for_screen(device, light_panel, "Ambient light panel did not reopen")
        device.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        wait_for(device, lambda node: "preview.invalid" in node.get("text", ""))
        print("Android kept the server draft after opening the light tool", flush=True)
        for language, key in (("fr", "appLanguageFrench"), ("en", "appLanguageEnglish")):
            choose("nativeTools")
            choose("appearance")
            choose(key)
            labels = json.loads((NATIVE / f"strings/{language}.json").read_text(encoding="utf-8"))
            wait_for(device, lambda node: node.get("text") == labels["appLanguage"])
            device.adb("shell", "input", "keyevent", "KEYCODE_BACK")
            wait_for(device, lambda node: "preview.invalid" in node.get("text", ""))
        print("Android switched languages without losing the connection draft", flush=True)
    finally:
        device.adb("shell", "am", "force-stop", APP)


def check_strain_plants(device):
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))

    def choose(text):
        tap(device, wait_for(device, lambda node: node.get("text") == text))

    device.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
    try:
        choose("Standalone")
        tap(device, wait_for(device, lambda node: node.get("content-desc") == labels["connectedMenu"]))
        choose(labels["strains"])
        choose("Aster")
        choose(labels["catalogViewPlants"])
        # The batch has 21 plants. The original plant belongs to a different strain.
        wait_for(device, lambda node: node.get("text") == "21")
        choose(labels["catalogAllPlants"])
        wait_for(device, lambda node: node.get("text") == "22")
        print("Android scoped the site dashboard to one strain and returned to all plants", flush=True)
    finally:
        device.adb("shell", "am", "force-stop", APP)


def check_file_history_back(device):
    labels = json.loads((NATIVE / "strings/en.json").read_text(encoding="utf-8"))
    device.adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")
    try:
        tap(device, wait_for(device, lambda node: node.get("content-desc") == labels["connectedMenu"]))
        for name in (labels["serverAdministration"], labels["fileExplorer"], "Archive", "Filed"):
            tap(device, wait_for(device, lambda node: node.get("text") == name))
        tap(device, wait_for(device, lambda node: node.get("content-desc") == labels["fileFormat"]))
        tap(device, wait_for(device, lambda node: node.get("text") == labels["filePdf"]))
        actions = labels["fileActions"] + " · Notes.pdf"
        tap(device, wait_for(device, lambda node: node.get("content-desc") == actions))
        tap(device, wait_for(device, lambda node: node.get("text") == labels["fileVersions"]))
        wait_for(device, lambda node: labels["currentVersion"] in node.get("text", ""))
        device.adb("shell", "input", "keyevent", "KEYCODE_BACK")
        wait_for(device, lambda node: node.get("content-desc") == actions)
        wait_for(device, lambda node: node.get("text") == labels["filePdf"])
        print("Android kept the format filter on Back from version history to a nested folder", flush=True)
    finally:
        device.adb("shell", "am", "force-stop", APP)


def standalone(via_ios=None, background=False):
    with TemporaryDirectory() as directory:
        work = Path(directory)
        build(work)
        (work / "avds").mkdir()
        # Boot one emulator at a time to bound memory use on CI runners.
        with emulator(work) as first:
            first.run("tools")
            check_connected_tools(first)
            first.run("plant-selection")
            files = backup(first)
            first.write("profile-v15.sqlite", legacy_profile(work))
            first.update()
            first.run("upgrade")
            check_strain_plants(first)
            check_file_history_back(first)
            if background:
                background_alert(first)
        if via_ios:
            files = round_trip_ios(files, via_ios)
        with emulator(work) as second:
            second.update()
            restore(second, files, via_ios=bool(via_ios))
            second.run("alerts-denied")
            second.adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
            second.run("alerts-allowed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--via-ios", choices=("iPhone", "iPad"),
                        help="Restore, edit and re-encrypt the Android backup on an Apple simulator first.")
    parser.add_argument("--background-alert", action="store_true",
                        help="Wait for the offline Android alarm and open the notification")
    args = parser.parse_args()
    standalone(args.via_ios, args.background_alert)

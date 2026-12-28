"""Test journal transfers or pair two virtual phones to a Mac profile over loopback."""

import argparse
import hashlib
import json
import os
import select
import socket
import ssl
import subprocess
from contextlib import contextmanager
from http.client import HTTPSConnection
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlencode
from uuid import uuid4


def prepare(work):
    gateway = Path(__file__).resolve().parents[2] / "infrastructure/desktop/lan"
    subprocess.run(["go", "test", "-c", "-o", work / "desktop-lan-test", "."], cwd=gateway,
                   env=dict(os.environ, GO111MODULE="off", CGO_ENABLED="0"), check=True, timeout=180)
    folder = work / "profile/network/127.0.0.1"
    folder.mkdir(parents=True)
    cert = folder / "server.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1",
                    "-addext", "extendedKeyUsage=serverAuth", "-keyout", folder / "server.key", "-out", cert],
                   stderr=subprocess.DEVNULL, check=True, timeout=30)
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return cert, probe.getsockname()[1]


@contextmanager
def host(runner, work, port):
    # Every restart must recover the same site, paired devices and journal from disk.
    with subprocess.Popen([runner, "--phone-host", work, str(port)], text=True,
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as process:
        def command(step):
            if step != "ready":
                print(step, file=process.stdin, flush=True)
            if not select.select([process.stdout], [], [], 30)[0]:
                raise TimeoutError(f"Host did not respond at {step}")
            reply = process.stdout.readline().strip()
            if step in ("invite", "invitePlants") and reply.startswith(f"https://127.0.0.1:{port}/#native-pairing="):
                return reply
            if reply != ("ready" if step == "ready" else "ok"):
                raise AssertionError(f"Host failed at {step}")

        try:
            command("ready")
            yield command
        finally:
            process.stdin.close()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                raise
        if process.returncode:
            raise AssertionError("Host did not exit cleanly")
    with socket.socket() as probe:
        probe.settimeout(3)
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            raise AssertionError("Sharing remained active after closing the host")


def exercise_guest(computer, reader, suffix):
    computer("shareWorkspace" + suffix)
    reader.run("guest-workspace")
    computer("hideWorkspace" + suffix)
    reader.run("plants-read")


def exercise(runner, work, port, iphone, android, reader):
    phones = (iphone, android)
    with host(runner, work, port) as computer:
        computer("seedPlants")
        for phone in phones:
            phone.pair(computer("invitePlants" if phone is reader else "invite"), "journal-pair")
            phone.run("plants-read" if phone is reader else "plants-private")
        suffix = "Apple" if reader is iphone else ""
        exercise_guest(computer, reader, suffix)
        computer("grant")
        android.run("resources")
        iphone.run("resources-private")
        computer("grantApple")
        iphone.run("resources")
        computer("hidePlants" + suffix)
        reader.run("plants-private")
        computer("sharePlants" + suffix)
        reader.run("plants-read")
        computer("write")
    reader.run("plants-read")
    for phone in phones:
        phone.run("resources-offline")
        phone.run("journal-queue")
        phone.run("journal-reopen")
    with host(runner, work, port) as computer:
        for phone in phones:
            phone.run("journal-resume")
        for phone in phones:
            phone.run("journal-read")
        computer("removeStock")
        computer("removeStockApple")
        for phone in phones:
            phone.run("resources-files-only")
        computer("grantStock")
        computer("remove")
        android.run("resources-private")
        computer("revoke")
    # The iPhone cannot learn about revocation until the next successful connection.
    iphone.run("journal-queue")
    with host(runner, work, port) as computer:
        iphone.run("journal-revoked")
        android.run("journal-disconnect")
        computer("verify")
    print("Both phones and the host verified three notes, revocation and shutdown.")


def exercise_apple(runner, work, port, phone):
    """Reuse the disposable update simulator without requiring an Android SDK on the Mac."""
    with host(runner, work, port) as computer:
        computer("seedPlants")
        phone.pair(computer("invitePlants"), "journal-pair")
        phone.run("plants-read")
        exercise_guest(computer, phone, "Apple")
        phone.run("resources-private")
        computer("grantApple")
        phone.run("resources")
        computer("hidePlantsApple")
        phone.run("plants-private")
        computer("sharePlantsApple")
        phone.run("plants-read")
        computer("writeSingle")
    for step in ("plants-read", "resources-offline", "journal-queue", "journal-reopen"):
        phone.run(step)
    with host(runner, work, port) as computer:
        phone.run("journal-resume")
        computer("removeStockApple")
        phone.run("resources-files-only")
        computer("revokeSingle")
    phone.run("journal-queue")
    with host(runner, work, port) as computer:
        phone.run("journal-revoked")
        computer("verifySingle")


def exercise_batch(runner, work, port, cert):
    tls = ssl.create_default_context(cafile=str(cert))
    headers = {"Content-Type": "application/json"}

    def request(method, path, status, body=None):
        client = HTTPSConnection("127.0.0.1", port, context=tls, timeout=15)
        try:
            payload = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
            client.request(method, "/api/v1/native/" + path, payload, headers)
            response = client.getresponse()
            if response.status != status:
                raise AssertionError(f"{method} {path.split('?')[0]} returned {response.status}, expected {status}")
            if status in (200, 201):
                return json.load(response)["data"]
        finally:
            client.close()

    with host(runner, work, port) as computer:
        computer("seedPlants")
        code = computer("invite").split("#native-pairing=")[1]
        session = request("POST", "redeem", 201, {"code": code, "label": "Transfer"})
        headers["Authorization"] = "Bearer " + session["token"]
        access = request("GET", "offline-sites", 200)
        site, = access["journalSiteIds"]
        query = {"site_id": site, "version": access["version"]}
        text = "Café & 🌱\u2028Notes\u2029Suite\u0085\n" + "é" * 216
        notes = [{"operation_id": str(uuid4()), "title": f"Note {i}", "body": text,
                  "occurred_at": "2026-01-03T11:00:00.123Z"} for i in range(50)]
        batch = dict(query, account_id=session["accountId"], device_id=session["deviceId"], notes=notes)
        path = "journal-notes/batch"
        ids = request("POST", path, 201, batch)
        catalog = "offline-plants?version=" + access["version"]
        if request("GET", catalog, 200)["plants"]:
            raise AssertionError("Journal invitation granted plant access")
        code = computer("invitePlants").split("#native-pairing=")[1]
        reader = request("POST", "redeem", 201, {"code": code, "label": "Viewer"})

    with host(runner, work, port) as computer:
        computer("grant")
        if request("GET", "offline-files", 200) or request("GET", "offline-sites", 200).get("sharedStock"):
            raise AssertionError("Another device can see shared resources")
        if request("POST", path, 200, batch) != ids:
            raise AssertionError("Receipts changed after restart")
        request("POST", path, 413, dict(batch, notes=[dict(n, body="é" * 500) for n in notes]))
        conflict = [dict(notes[0], operation_id=str(uuid4())), dict(notes[-1], body="Changed")]
        request("POST", path, 409, dict(batch, notes=conflict))
        page = request("GET", "journal-notes?" + urlencode(query), 200)
        saved = {n["id"]: n["body"] for n in page["notes"]}
        if page["hasMore"] or len(saved) != 50 or saved != dict.fromkeys(ids, notes[0]["body"]):
            raise AssertionError("Journal changed after retry or rejection")
        request("DELETE", "session", 204)
        request("POST", path, 401, batch)
        headers["Authorization"] = "Bearer " + reader["token"]
        request("GET", catalog, 409)
        version = request("GET", "offline-sites", 200)["version"]
        catalog = "offline-plants?version=" + version
        result = request("GET", catalog, 200)
        if result["version"] != version:
            raise AssertionError("Wrong catalog version")
        plant, = result["plants"]
        if (plant["name"] != "Flora" or plant["strain"] != "Rose" or plant["location"] != ["Remote"]
                or plant["phase"] != "planned" or any(plant["summary"].values())
                or any(plant[key] for key in ("canPhotograph", "canWater", "canMaintain", "canCopy"))):
            raise AssertionError("Unexpected plant summary or permissions")
        history = "offline-plants/" + plant["id"] + "/history?"
        request("GET", history + urlencode(dict(version=version, plant_version=1)), 404)
        computer("grantHistory")
        version = request("GET", "offline-sites", 200)["version"]
        catalog = "offline-plants?version=" + version
        shared, = request("GET", catalog, 200)["plants"]
        assert shared["canCopy"] and shared["version"] == 2
        details = request("GET", history + urlencode(dict(version=version, plant_version=2)), 200)
        assert [event["comment"] for event in details["events"]] == ["", "Private details"]
        attachment, = details["files"]
        photo = "offline-files/" + attachment["file"]["id"]
        assert attachment["eventIds"] == [details["events"][1]["id"]]
        client = HTTPSConnection("127.0.0.1", port, context=tls, timeout=15)
        try:
            client.request("GET", "/api/v1/native/" + photo, headers=headers)
            response = client.getresponse()
            assert response.status == 200 and hashlib.sha256(response.read()).hexdigest() == attachment["file"]["sha256"]
        finally:
            client.close()
        request("POST", "offline-plants/import", 404, {})
        request("POST", "resources", 404, {"kind": "stock"})
        article, = request("GET", "offline-sites", 200)["sharedStock"]
        assert "3.75 kg" in article["name"]
        assert not request("GET", "offline-files?search=hidden", 200)
        file, = request("GET", "offline-files?search=REPORT", 200)
        assert file["name"] == "Report.pdf" and file["size"] == 2 * 1024 * 1024
        selection = "offline-files/selection"
        request("POST", selection, 422, {"ids": [file["id"]] * 5})
        chosen = request("POST", selection, 200, {"ids": [file["id"]]})
        receipt = {"ticket": chosen["ticket"]}
        assert request("POST", selection, 200, receipt)["valid"]
        computer("hidePlants")
        request("GET", catalog, 409)
        restricted = request("GET", "offline-sites", 200)
        assert not request("GET", "offline-plants?version=" + restricted["version"], 200)["plants"]
        assert restricted["sharedStock"] == [article]
        request("GET", photo, 404)
        assert request("POST", selection, 200, receipt)["valid"]
        computer("sharePlants")
        request("GET", photo, 404)
        computer("removeStock")
        assert not request("GET", "offline-sites", 200).get("sharedStock")
        if not request("POST", selection, 200, receipt)["valid"]:
            raise AssertionError("Removing an unrelated stock grant canceled the selected download")
        computer("grantStock")
        assert request("POST", selection, 200, receipt)["valid"]
        computer("enableStock")
        access = request("GET", "offline-sites", 200)
        stock = "offline-stock?version=" + access["version"]
        balance, = request("GET", stock, 200)["balances"]
        assert balance["units"] == 3750 and balance["decimals"] == 2
        item = "offline-stock/" + balance["id"]
        movement = dict(account_id=reader["accountId"], device_id=reader["deviceId"], request_id=str(uuid4()),
                        kind="issue", source={"id": balance["locationId"]}, quantity="1.25", version=balance["version"])
        request("POST", item, 422, dict(movement, source={"id": {"nested": "invalid"}}))
        saved = request("POST", item, 201, movement)
        assert request("POST", item, 200, movement) == saved
        request("POST", item, 409, dict(movement, request_id=str(uuid4())))
        ledger = item + "/ledger"
        version = balance["version"] + 1
        query = ledger + "?" + urlencode(dict(version=access["version"], item_version=version))
        assert request("GET", query, 200)["units"] == 2500
        lines = [dict(id=str(uuid4()), delta=250, time=1767447000123)]
        batch = dict(account_id=reader["accountId"], device_id=reader["deviceId"], version=access["version"],
                     item_version=version, movements=lines)
        request("POST", ledger, 422, dict(batch, movements=[dict(lines[0], delta=[250])]))
        request("POST", ledger, 422, dict(batch, movements=lines + [dict(lines[0], id=str(uuid4()), delta=-5000)]))
        assert request("GET", query, 200)["units"] == 2500
        assert request("POST", ledger, 201, batch)["units"] == 2750
        request("POST", ledger, 409, batch)
        computer("disableStock")
        request("GET", stock, 409)
        request("POST", item, 404, movement)
        assert "2.75 kg" in request("GET", "offline-sites", 200)["sharedStock"][0]["name"]
        assert request("POST", selection, 200, receipt)["valid"]
        path = "offline-files/" + file["id"]
        client = HTTPSConnection("127.0.0.1", port, context=tls, timeout=15)
        try:
            client.request("GET", "/api/v1/native/" + path, headers=headers)
            response = client.getresponse()
            assert response.status == 200 and response.getheader("ETag") == '"' + file["sha256"] + '"'
            initial = response.read(1024)
            assert initial.startswith(b"%PDF-")
            client.close()
            client.request("GET", "/api/v1/native/" + path, headers={
                **headers, "Range": "bytes=1024-", "If-Range": response.getheader("ETag"),
            })
            resumed = client.getresponse()
            assert resumed.status == 206 and hashlib.sha256(initial + resumed.read()).hexdigest() == file["sha256"]
        finally:
            client.close()
        computer("remove")
        assert not request("POST", selection, 200, receipt)["valid"]
        request("GET", path, 404)
        assert not request("GET", "offline-sites", 200).get("sharedStock")
        assert not request("GET", "offline-files", 200)
        request("DELETE", "session", 204)
        request("GET", catalog, 401)
    print("Desktop HTTPS passed: 50 notes, restart, replay, rollback, scoped plants, stock, resumed file and revocation.")


def main(runner, batch, reader):
    with TemporaryDirectory() as folder:
        work = Path(folder).resolve()
        cert, port = prepare(work)
        if batch:
            return exercise_batch(runner, work, port, cert)
        import android_emulator
        import apple_simulator

        android_emulator.build(work)
        (work / "avds").mkdir()
        app = apple_simulator.build()
        with android_emulator.emulator(work, cert, port) as android:
            with apple_simulator.simulator("iPhone", app, cert) as iphone:
                exercise(runner, work, port, iphone, android, iphone if reader == "iphone" else android)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runner", type=Path)
    parser.add_argument("--batch", action="store_true", help="Test desktop HTTPS transfers without phones")
    parser.add_argument("--reader", choices=("iphone", "android"), default="iphone", help="Phone granted plant access")
    args = parser.parse_args()
    main(args.runner.resolve(strict=True), args.batch, args.reader)

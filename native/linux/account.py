"""Worker-only server requests and Secret Service storage for the GTK app."""

import gi

from gi.repository import GLib

try:
    gi.require_version("Secret", "1")
    from gi.repository import Secret
except (ImportError, ValueError):
    Secret = None


class Keyring:
    schema = Secret.Schema.new(
        "app.canabicultarr.Prototype.Native", Secret.SchemaFlags.NONE,
        {"slot": Secret.SchemaAttributeType.STRING},
    ) if Secret is not None else None
    attrs = {"slot": "connection"}

    def load(self):
        if Secret is None:
            raise OSError("Secret Service unavailable")
        return Secret.password_lookup_sync(self.schema, self.attrs, None)

    def save(self, session):
        if not Secret.password_store_sync(
            self.schema, self.attrs, Secret.COLLECTION_DEFAULT, "Canabicultarr", session, None
        ):
            raise OSError("Secret Service did not accept the credential")

    def remove(self):
        if not Secret.password_clear_sync(self.schema, self.attrs, None):
            raise OSError("Secret Service did not remove the credential")


class Account:
    def __init__(self, engine, vault):
        self.engine = engine
        self.vault = vault

    def request(self, operation, **options):
        try:
            session = self.vault.load()
            if operation == "connect":
                if session:
                    return {"error": "deviceConflict"}
                result = self.engine.connection(operation, **options)
                if result.get("error"):
                    return result
                session = result["session"]
                try:
                    self.vault.save(session)
                except (GLib.Error, OSError):
                    revoked = self.engine.connection("revokeUnstored", session=session)
                    return {"error": "unsavedConnection" if revoked.get("error") else "keychainError"}
            if not session:
                return {}
            if operation == "disconnect":
                result = self.engine.connection(operation, session=session, **options)
                if not result.get("error"):
                    self.vault.remove()
                return result
            if operation in ("refresh", "workspace"):
                return self.engine.connection(operation, session=session, **options)
            return self.engine.connection("refresh", session=session)
        except (GLib.Error, OSError):
            return {"error": "keychainError"}

    def workspace(self, target, photo=None):
        if not target["screen"].startswith(("server", "guest")):
            return {"error": "accessDenied"}
        fields = ("screen", "id", "page", "search", "save", "values", "exportFormat", "reportAsOf", "reportLocale")
        request = {key: target[key] for key in fields if key in target}
        if photo is not None:
            if target["screen"] != "serverUploadImage" or not target.get("save"):
                return {"error": "invalidRequest"}
            response = self.request("workspace", workspace=request, photo=photo)
        else:
            response = self.request("workspace", workspace=request)
        if not response:
            return {"error": "sessionExpired"}
        if response.get("error"):
            return {"error": response["error"]}
        return response.get("record") or {"error": "invalidServerResponse"}


def read_qr(path):
    try:
        from PIL import Image
        import zxingcpp
    except ImportError:
        return {"error": "invalidQR"}

    try:
        if path.is_file() and 0 < path.stat().st_size <= 10_485_760:
            with Image.open(path, formats=("JPEG", "PNG", "WEBP")) as image:
                if image.width * image.height <= 16_777_216:
                    image.thumbnail((1600, 1600))
                    gray = image.convert("RGBA").convert("L")
                    codes = zxingcpp.read_barcodes(gray, formats=zxingcpp.BarcodeFormat.QRCode)
                    if len(codes) == 1 and len(codes[0].text) <= 512:
                        return {"link": codes[0].text}
    except (OSError, Image.DecompressionBombError, ValueError):
        return {"error": "invalidQR"}
    return {"error": "invalidQR"}

"""Archive iOS locally or deliver a tagged candidate to App Store Connect from CI."""
import argparse
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
from tempfile import TemporaryDirectory

NATIVE = Path(__file__).resolve().parents[1]
FRONTEND = NATIVE.parent / "frontend"
OUTPUT = NATIVE / "build/ios"
PROJECT = NATIVE / "ios/Canabicultarr.xcodeproj"
PERMISSIONS = {
    "NSBluetoothAlwaysUsageDescription": "bleReason",
    "NSCameraUsageDescription": "cameraReason",
    "NSFaceIDUsageDescription": "unlockReason",
    "NSLocalNetworkUsageDescription": "networkReason",
}


def run(*command):
    subprocess.run(command, cwd=NATIVE, check=True)


def write_plist(path, data):
    path.write_bytes(plistlib.dumps(data))


def prepare(encryption=None):
    resources = OUTPUT / "Resources"
    icons = resources / "Images.xcassets/AppIcon.appiconset"
    icons.mkdir(parents=True, exist_ok=True)
    run("python3", "-B", NATIVE / "icons/catalog.py", icons.parent)
    shutil.copyfile(NATIVE / "icons/NOTICE.txt", resources / "WebIcons-LICENSE.txt")
    for name in ("app-192.png", "app-192-light.png"):
        shutil.copyfile(FRONTEND / "public/icons" / name, resources / name)
    for name in ("en.json", "fr.json", "stages.json"):
        shutil.copyfile(NATIVE / "strings" / name, resources / name)

    branding = FRONTEND / "branding"
    palette = json.loads((branding / "palette.json").read_text())
    run("xcrun", "swift", NATIVE / "ios/AppIcon.swift", branding / "mark.png",
        palette["colors"]["dark_background"], icons / "AppIcon.png")
    (icons / "Contents.json").write_text(json.dumps({
        "images": [{"filename": "AppIcon.png", "idiom": "universal", "platform": "ios", "size": "1024x1024"}],
        "info": {"author": "xcode", "version": 1},
    }))
    write_plist(resources / "PrivacyInfo.xcprivacy", {
        "NSPrivacyAccessedAPITypes": [{
            "NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryUserDefaults",
            "NSPrivacyAccessedAPITypeReasons": ["CA92.1"],
        }],
    })
    orientations = ["UIInterfaceOrientation" + value for value in ("Portrait", "LandscapeLeft", "LandscapeRight")]
    info = {
        "CFBundleName": "$(PRODUCT_NAME)",
        "CFBundleIdentifier": "$(PRODUCT_BUNDLE_IDENTIFIER)",
        "CFBundleExecutable": "$(EXECUTABLE_NAME)",
        "CFBundlePackageType": "APPL",
        "CFBundleInfoDictionaryVersion": "6.0",
        "CFBundleShortVersionString": "$(MARKETING_VERSION)",
        "CFBundleVersion": "$(CURRENT_PROJECT_VERSION)",
        "CFBundleDevelopmentRegion": "en",
        "LSRequiresIPhoneOS": True,
        "UILaunchScreen": {},
        "UISupportedInterfaceOrientations": orientations,
        "UISupportedInterfaceOrientations~ipad": orientations + ["UIInterfaceOrientationPortraitUpsideDown"],
    }
    if encryption is not None:
        info["ITSAppUsesNonExemptEncryption"] = encryption
    for language in ("en", "fr"):
        strings = json.loads((resources / f"{language}.json").read_text())
        descriptions = {permission: strings[key] for permission, key in PERMISSIONS.items()}
        folder = resources / f"{language}.lproj"
        folder.mkdir(exist_ok=True)
        write_plist(folder / "InfoPlist.strings", descriptions)
        if language == "en":
            info.update(descriptions)
    write_plist(OUTPUT / "Info.plist", info)


def validate_archive(archive, bundle, version, revision):
    app = archive / "Products/Applications/Canabicultarr.app"
    info = plistlib.loads((app / "Info.plist").read_bytes())
    expected = {
        "CFBundleIdentifier": bundle,
        "CFBundleShortVersionString": version,
        "CFBundleVersion": revision,
        "CFBundleSupportedPlatforms": ["iPhoneOS"],
        "UIDeviceFamily": [1, 2],
        "MinimumOSVersion": "17.0",
    }
    for key, value in expected.items():
        if info.get(key) != value:
            raise ValueError(f"Incorrect {key} in archived iOS app.")
    if int(info["DTPlatformVersion"].split(".")[0]) < 26:
        raise ValueError("Use the iOS 26 SDK or later for App Store Connect.")
    for name in ("Canabicultarr", "Assets.car", "WebIcons-LICENSE.txt", "PrivacyInfo.xcprivacy", "app-192.png",
                 "app-192-light.png", "en.json", "fr.json", "stages.json"):
        if not (app / name).stat().st_size:
            raise ValueError(f"Empty resource: {name}")
    for language in ("en", "fr"):
        messages = plistlib.loads((app / f"{language}.lproj/InfoPlist.strings").read_bytes())
        if not all(messages.get(key) and info.get(key) for key in PERMISSIONS):
            raise ValueError(f"Missing usage description in {language}.")


def build(upload):
    version = json.loads((FRONTEND / "package.json").read_text())["version"]
    revision = os.getenv("GITHUB_RUN_NUMBER", "1") + "." + os.getenv("GITHUB_RUN_ATTEMPT", "1")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[0-9]+)?", version):
        raise ValueError("Invalid app version.")
    if upload:
        revision = os.getenv("IOS_BUILD_NUMBER", "")
        if not re.fullmatch(r"[1-9][0-9]{0,3}", revision):
            raise ValueError("Check IOS_BUILD_NUMBER from the TestFlight preflight.")
    elif not re.fullmatch(r"[1-9][0-9]*\.[1-9][0-9]*", revision):
        raise ValueError("Invalid build number.")
    bundle = "app.canabicultarr.prototype"
    private_key = os.environ.pop("ASC_PRIVATE_KEY", "")
    with TemporaryDirectory() as work:
        options = ["CODE_SIGNING_ALLOWED=NO"]
        if upload:
            bundle, team, auth = signing(version, Path(work), private_key)
            options = ["DEVELOPMENT_TEAM=" + team, *auth]
        encryption = os.getenv("IOS_USES_NON_EXEMPT_ENCRYPTION", "") if upload else ""
        if encryption not in ("", "true", "false"):
            raise ValueError("Check IOS_USES_NON_EXEMPT_ENCRYPTION in the testflight environment.")
        prepare(None if not encryption else encryption == "true")
        archive = OUTPUT / "Canabicultarr.xcarchive"
        marketing = version.split("-")[0]
        run("xcodebuild", "-quiet", "-project", PROJECT, "-scheme", "Canabicultarr",
            "-configuration", "Release", "-destination", "generic/platform=iOS",
            "-derivedDataPath", OUTPUT / "DerivedData", "-archivePath", archive,
            "PRODUCT_BUNDLE_IDENTIFIER=" + bundle, "MARKETING_VERSION=" + marketing,
            "CURRENT_PROJECT_VERSION=" + revision, *options, "archive")
        validate_archive(archive, bundle, marketing, revision)
        print(f"Checked iPhone and iPad archive {marketing} ({revision}): {archive}")
        if upload:
            export = Path(work) / "ExportOptions.plist"
            write_plist(export, {
                "method": "app-store-connect", "destination": "upload", "teamID": team,
                "signingStyle": "automatic", "manageAppVersionAndBuildNumber": False,
                "testFlightInternalTestingOnly": False,
            })
            run("xcodebuild", "-exportArchive", "-archivePath", archive, "-exportPath", Path(work) / "Export",
                "-exportOptionsPlist", export, *auth)


def signing(version, folder, key):
    if (os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("GITHUB_EVENT_NAME") != "push"
            or os.getenv("IOS_TESTFLIGHT_ENABLED") != "true"
            or os.getenv("GITHUB_REF") != "refs/tags/v" + version):
        raise ValueError("Only a matching pushed release tag may upload to Apple.")

    def setting(name, pattern):
        value = os.getenv(name, "")
        if not re.fullmatch(pattern, value):
            raise ValueError(f"Set {name} in the testflight environment.")
        return value

    bundle = setting("IOS_BUNDLE_ID", r"[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+")
    team = setting("APPLE_TEAM_ID", r"[A-Z0-9]{10}")
    key_id = setting("ASC_KEY_ID", r"[A-Z0-9]{10}")
    issuer = setting("ASC_ISSUER_ID", r"[0-9A-Fa-f]{8}-(?:[0-9A-Fa-f]{4}-){3}[0-9A-Fa-f]{12}")
    if not key.strip().startswith("-----BEGIN PRIVATE KEY-----") or not key.strip().endswith("-----END PRIVATE KEY-----"):
        raise ValueError("Set ASC_PRIVATE_KEY to the contents of the team API key.")
    path = folder / f"AuthKey_{key_id}.p8"
    with path.open("x", encoding="ascii") as output:
        os.fchmod(output.fileno(), 0o600)
        output.write(key.strip() + "\n")
    return bundle, team, [
        "-allowProvisioningUpdates", "-authenticationKeyPath", path,
        "-authenticationKeyID", key_id, "-authenticationKeyIssuerID", issuer,
    ]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("check", "upload"))
    try:
        build(parser.parse_args().action == "upload")
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"iOS distribution failed: {error}\n")

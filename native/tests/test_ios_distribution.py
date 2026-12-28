"""Exercise Apple release gating without a signing identity or network access."""
import importlib.util
import json
import os
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("distribute", Path(__file__).parents[1] / "ios/distribute.py")
ios = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ios)


@unittest.skipUnless(sys.platform == "darwin", "Requires the macOS image decoder")
class AppIconTests(unittest.TestCase):
    def test_icon_is_opaque_and_preserves_the_background_and_artwork(self):
        with tempfile.TemporaryDirectory() as work, patch.object(ios, "OUTPUT", Path(work)):
            ios.prepare()
            self.assertNotIn("ITSAppUsesNonExemptEncryption", plistlib.loads((ios.OUTPUT / "Info.plist").read_bytes()))
            icon = ios.OUTPUT / "Resources/Images.xcassets/AppIcon.appiconset/AppIcon.png"
            # Checking only the PNG header missed a corrupt RGBA-to-RGB conversion.
            decoded = subprocess.check_output(["xcrun", "swift", "-e", """
                import AppKit
                let data = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
                let image = NSBitmapImageRep(data: data)!
                print(image.pixelsWide, image.pixelsHigh, image.hasAlpha)
                for y in [0, image.pixelsHigh / 2] {
                    let colors = (0..<image.pixelsWide).compactMap { image.colorAt(x: $0, y: y) }
                    print(Set(colors).count)
                }
            """, icon], text=True)
            metadata, edge, center = decoded.splitlines()
            self.assertEqual(metadata, "1024 1024 false")
            self.assertEqual(int(edge), 1, "Corrupt background in the app icon")
            self.assertGreater(int(center), 1, "Missing artwork in the app icon")


class DistributionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        (self.root / "package.json").write_text(json.dumps({"version": "1.2.3-beta.1"}))
        for change in (
            patch.object(ios, "FRONTEND", self.root),
            patch.object(ios, "OUTPUT", self.root),
            patch.object(ios, "prepare"),
            patch.dict(os.environ, {
                "GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "push", "GITHUB_REF": "refs/tags/v1.2.3-beta.1",
                "IOS_TESTFLIGHT_ENABLED": "true", "GITHUB_RUN_NUMBER": "71", "GITHUB_RUN_ATTEMPT": "3", "IOS_BUILD_NUMBER": "5",
                "IOS_BUNDLE_ID": "org.example.journal", "APPLE_TEAM_ID": "TESTABC123",
                "ASC_KEY_ID": "DEMO123456", "ASC_ISSUER_ID": "00000000-0000-0000-0000-000000000000",
                "ASC_PRIVATE_KEY": "-----BEGIN PRIVATE KEY-----\nfixture\n-----END PRIVATE KEY-----",
            }, clear=True),
        ):
            change.start()
            self.addCleanup(change.stop)

    @patch.object(ios, "run")
    def test_only_matching_pushed_tags_can_start_signing(self, run):
        for event, ref in [("pull_request", "refs/tags/v1.2.3-beta.1"),
                           ("workflow_dispatch", "refs/tags/v1.2.3-beta.1"),
                           ("push", "refs/heads/master"), ("push", "refs/tags/v1.2.3")]:
            with self.subTest(event=event, ref=ref), patch.dict(os.environ, GITHUB_EVENT_NAME=event, GITHUB_REF=ref):
                with self.assertRaisesRegex(ValueError, "matching pushed release tag"):
                    ios.build(True)
        run.assert_not_called()

    @patch.object(ios, "run")
    def test_incomplete_or_invalid_signing_settings_stop_before_xcode(self, run):
        for name, value in [("IOS_USES_NON_EXEMPT_ENCRYPTION", "unknown"),
                            ("IOS_BUILD_NUMBER", ""), ("IOS_BUILD_NUMBER", "0"),
                            ("IOS_BUNDLE_ID", "bad/id"), ("APPLE_TEAM_ID", ""), ("ASC_PRIVATE_KEY", ""),
                            ("ASC_KEY_ID", "../wrong"), ("ASC_ISSUER_ID", "unknown")]:
            with self.subTest(name=name), patch.dict(os.environ, {name: value}):
                with self.assertRaisesRegex(ValueError, name):
                    ios.build(True)
        run.assert_not_called()

    @patch.object(ios, "run")
    def test_disabled_distribution_cannot_sign(self, run):
        with patch.dict(os.environ, IOS_TESTFLIGHT_ENABLED="false"):
            with self.assertRaisesRegex(ValueError, "matching pushed release tag"):
                ios.build(True)
        run.assert_not_called()

    @patch.object(ios, "validate_archive")
    @patch.object(ios, "run")
    def test_local_check_never_signs_or_uploads(self, run, validate):
        ios.build(False)
        self.assertEqual(run.call_count, 1)
        self.assertIn("CODE_SIGNING_ALLOWED=NO", run.call_args.args)
        self.assertNotIn("-allowProvisioningUpdates", run.call_args.args)
        validate.assert_called_once()

    @patch.object(ios, "run")
    @patch.object(ios, "validate_archive")
    def test_export_answer_requires_an_explicit_setting(self, validate, run):
        for setting, answer in [("", None), ("true", True), ("false", False)]:
            with self.subTest(setting=setting), patch.dict(os.environ, IOS_USES_NON_EXEMPT_ENCRYPTION=setting):
                ios.build(True)
                ios.prepare.assert_called_with(answer)

    @patch.object(ios, "validate_archive")
    def test_candidate_remains_eligible_for_app_store_review(self, validate):
        keys = []

        def xcode(*command):
            self.assertNotIn("ASC_PRIVATE_KEY", os.environ)
            key = command[command.index("-authenticationKeyPath") + 1]
            self.assertEqual(key.stat().st_mode & 0o777, 0o600)
            keys.append(key)
            if "-exportArchive" in command:
                validate.assert_called_once_with(self.root / "Canabicultarr.xcarchive", "org.example.journal", "1.2.3", "5")
                options = plistlib.loads(command[command.index("-exportOptionsPlist") + 1].read_bytes())
                self.assertEqual((options["method"], options["destination"]), ("app-store-connect", "upload"))
                self.assertFalse(options["testFlightInternalTestingOnly"])
                self.assertFalse(options["manageAppVersionAndBuildNumber"])

        with patch.object(ios, "run", side_effect=xcode) as run:
            ios.build(True)
        self.assertEqual(len(keys), 2)
        self.assertIn("-exportArchive", run.call_args.args)
        self.assertFalse(any(key.exists() for key in keys))

    @patch.object(ios, "run")
    def test_wrong_version_stops_before_upload_and_removes_key(self, run):
        app = self.root / "Canabicultarr.xcarchive/Products/Applications/Canabicultarr.app"
        app.mkdir(parents=True)
        ios.write_plist(app / "Info.plist", {
            "CFBundleIdentifier": "org.example.journal",
            "CFBundleShortVersionString": "1.2.2",
        })
        with self.assertRaisesRegex(ValueError, "CFBundleShortVersionString"):
            ios.build(True)
        self.assertEqual(run.call_count, 1)
        command = run.call_args.args
        self.assertFalse(command[command.index("-authenticationKeyPath") + 1].exists())

"""Small offline regression checks for real pinned mock metadata."""

import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import socket
import time
import urllib.request
from urllib.parse import urlparse

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from generate_fixtures import generate
import prepare_mock


class MockManifestTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.manifest = json.loads((ROOT / "mock/manifest.json").read_text())

    def test_exact_game_policy(self):
        self.assertEqual(self.manifest["schemaVersion"], 1)
        self.assertGreater(self.manifest["revisionNumber"], 0)
        self.assertEqual(self.manifest["minecraft"], {
            "version": "26.2", "loader": "fabric", "loaderVersion": "0.20.1", "javaMajor": 25
        })
        self.assertEqual(self.manifest["security"], {"unknownMods": "quarantine"})

    def test_seven_mods_with_immutable_pins(self):
        wanted = {"fabric-api", "sodium", "iris", "entity-culling", "ferritecore", "lithium", "immediatelyfast"}
        mods = self.manifest["mods"]
        self.assertEqual({m["id"] for m in mods}, wanted)
        self.assertEqual(len(mods), 7)
        for mod in mods:
            self.assertGreater(mod["size"], 0)
            self.assertRegex(mod["sha512"], re.compile(r"^[a-f0-9]{128}$"))
            address = urlparse(mod["url"])
            self.assertEqual(address.scheme, "https")
            self.assertEqual(address.hostname, "cdn.modrinth.com")

    def test_actual_background_digest(self):
        background = ROOT / "mock" / "assets" / "bg.webp"
        self.assertEqual(hashlib.sha256(background.read_bytes()).hexdigest(),
                         self.manifest["appearance"]["background"]["sha256"])
        self.assertEqual(background.read_bytes(), (ROOT / "src" / "assets" / "bg.webp").read_bytes())

    def test_error_fixtures(self):
        fixtures = ROOT / "mock" / "fixtures"
        self.assertEqual(json.loads((fixtures / "incompatible-schema.json").read_text())["schemaVersion"], 999)
        self.assertGreater(json.loads((fixtures / "version-update.json").read_text())["revisionNumber"], self.manifest["revisionNumber"])
        self.assertEqual(len(json.loads((fixtures / "missing-mod.json").read_text())["mods"]), 6)
        with self.assertRaises(json.JSONDecodeError):
            json.loads((fixtures / "invalid-manifest.json").read_text())

    def test_custom_localhost_port_preserves_immutable_artifact_pins(self):
        with tempfile.TemporaryDirectory(prefix="luminants-mock-port-") as temp:
            subprocess.run(
                [sys.executable, str(ROOT / "scripts/prepare_mock.py"), "8766", temp],
                check=True,
                capture_output=True,
                text=True,
            )
            selected = json.loads((pathlib.Path(temp) / "manifest.json").read_text())
            self.assertEqual(selected["mods"], self.manifest["mods"])
            self.assertEqual(selected["appearance"]["background"]["sha256"],
                             self.manifest["appearance"]["background"]["sha256"])
            self.assertEqual(selected["appearance"]["background"]["url"],
                             "http://127.0.0.1:8766/assets/bg.webp")

    def test_generated_negative_and_stale_plan_fixtures(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = pathlib.Path(temp)
            generate(ROOT / "mock/manifest.json", directory)
            read = lambda name: json.loads((directory / name).read_text(encoding="utf-8"))
            update = read("version-update.json")
            conflict = read("conflicting-update.json")
            self.assertEqual(update["revisionNumber"], conflict["revisionNumber"])
            self.assertNotEqual(update, conflict)
            self.assertEqual(update["mods"], self.manifest["mods"])
            legacy = read("unsupported-26.1.json")
            self.assertEqual(legacy["minecraft"]["version"], "26.1")
            self.assertEqual(legacy["mods"], self.manifest["mods"])
            self.assertNotEqual(read("corrupted-background.json")["appearance"]["background"]["sha256"], self.manifest["appearance"]["background"]["sha256"])
            self.assertEqual(read("stale-26.1-plan.json")["artifacts"], [])
            self.assertEqual(read("stale-26.1-plan.json")["main_class"], "")

    def test_prepare_refuses_nonempty_destination_and_preserves_default_bytes(self):
        with tempfile.TemporaryDirectory() as temp:
            command = [sys.executable, str(ROOT / "scripts/prepare_mock.py"), "8765", temp]
            subprocess.run(command, check=True, capture_output=True)
            target = pathlib.Path(temp) / "manifest.json"
            self.assertEqual(target.read_bytes(), (ROOT / "mock/manifest.json").read_bytes())
            self.assertNotEqual(subprocess.run(command, capture_output=True).returncode, 0)

    def test_mock_dev_child_excludes_legacy_account_configuration(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        inherited = {
            "LUMINANTS_MICROSOFT_CLIENT_ID": "synthetic-id",
            "LUMINANTS_MICROSOFT_REDIRECT_URI": "synthetic-redirect",
            "LUMINANTS_MICROSOFT_CLIENT_SECRET": "synthetic-secret",
            "luminants_xbox_redirect_uri": "synthetic-legacy-redirect",
            "LUMINANTS_MANIFEST_PUBLIC_KEYS": "synthetic-public-key",
        }
        with mock.patch.dict(os.environ, inherited):
            with mock.patch.object(prepare_mock.subprocess, "call", return_value=17) as child:
                self.assertEqual(prepare_mock.serve(port, "manifest.json", False), 17)
                child.assert_called_once()
                env = child.call_args.kwargs["env"]
                self.assertEqual(env["LUMINANTS_DATA"], f"http://127.0.0.1:{port}/manifest.json")
                self.assertEqual(env["LUMINANTS_MANIFEST_PUBLIC_KEYS"], inherited["LUMINANTS_MANIFEST_PUBLIC_KEYS"])
                self.assertFalse(any(
                    name.upper().startswith(("LUMINANTS_MICROSOFT_", "LUMINANTS_XBOX_"))
                    for name in env
                ))
                for name, value in inherited.items():
                    self.assertEqual(os.environ[name], value)

    def test_server_selected_fixture_and_occupied_port(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
            command = [sys.executable, str(ROOT / "scripts/prepare_mock.py"), str(port), "--serve-only", "--fixture", "fixtures/conflicting-update.json"]
            self.assertNotEqual(subprocess.run(command, capture_output=True, timeout=10).returncode, 0)
        with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as process:
            try:
                url = f"http://127.0.0.1:{port}/fixtures/conflicting-update.json"
                for _ in range(50):
                    try:
                        with urllib.request.urlopen(url, timeout=1) as response:
                            selected = json.load(response)
                        break
                    except OSError:
                        if process.poll() is not None:
                            self.fail("Mock server exited before becoming ready")
                        time.sleep(0.1)
                else:
                    self.fail("Mock server did not become ready")
                self.assertEqual(selected["mods"], self.manifest["mods"])
                self.assertTrue(selected["revision"].endswith("-conflict"))
                self.assertEqual(selected["appearance"]["background"]["url"], f"http://127.0.0.1:{port}/assets/bg.webp")
            finally:
                process.terminate()
                process.communicate(timeout=10)


if __name__ == "__main__":
    unittest.main()

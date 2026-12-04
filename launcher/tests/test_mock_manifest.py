"""Offline checks for the single bundled configuration and synthetic fixtures."""

import hashlib
import json
import pathlib
import re
import sys
import tempfile
import unittest
from urllib.parse import urlparse

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from generate_fixtures import generate


class BundledManifestTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = ROOT / "src/assets/manifest.json"
        cls.manifest = json.loads(cls.source.read_text(encoding="utf-8"))

    def test_exact_game_policy(self):
        self.assertEqual(self.manifest["schemaVersion"], 1)
        self.assertGreater(self.manifest["revisionNumber"], 0)
        self.assertTrue(self.manifest["minecraft"]["version"])
        self.assertEqual(self.manifest["minecraft"]["loader"], "fabric")
        self.assertTrue(self.manifest["minecraft"]["loaderVersion"])
        self.assertEqual(self.manifest["minecraft"]["javaMajor"], 25)
        self.assertEqual(self.manifest["security"]["unknownMods"], "quarantine")
        self.assertTrue(self.manifest["security"]["assetHosts"])
        self.assertNotIn("appearance", self.manifest)

    def test_bundled_mods_with_immutable_pins(self):
        mods = self.manifest["mods"]
        self.assertTrue(mods)
        self.assertEqual(len({m["id"] for m in mods}), len(mods))
        for mod in mods:
            self.assertGreater(mod["size"], 0)
            self.assertRegex(mod["sha512"], re.compile(r"^[a-f0-9]{128}$"))
            if mod["url"] == "bundled:luminants":
                self.assertEqual(mod["id"], "luminants")
                artifact = ROOT / "src-tauri/resources/luminants-fabric.jar"
                content = artifact.read_bytes()
                self.assertEqual(mod["size"], len(content))
                self.assertEqual(mod["sha512"], hashlib.sha512(content).hexdigest())
                continue
            address = urlparse(mod["url"])
            self.assertEqual(address.scheme, "https")
            self.assertIn(address.hostname, self.manifest["security"]["assetHosts"])

    def test_local_art_is_a_real_webp(self):
        content = (ROOT / "src/assets/bg.webp").read_bytes()
        self.assertGreater(len(content), 12)
        self.assertEqual(content[:4], b"RIFF")
        self.assertEqual(content[8:12], b"WEBP")

    def test_negative_fixtures_use_bundled_source(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = pathlib.Path(temp)
            generate(self.source, directory)
            read = lambda name: json.loads((directory / name).read_text(encoding="utf-8"))
            update = read("version-update.json")
            self.assertEqual(update["revisionNumber"], self.manifest["revisionNumber"] + 1)
            self.assertEqual(update["mods"], self.manifest["mods"])
            self.assertEqual(read("unsupported-java.json")["minecraft"]["javaMajor"], 21)
            self.assertEqual(len(read("reduced-mod-set.json")["mods"]), len(self.manifest["mods"]) - 1)
            self.assertEqual(read("incompatible-schema.json")["schemaVersion"], 999)
            self.assertEqual(read("unapproved-host.json")["mods"][0]["url"], "https://untrusted.example/malicious.jar")
            self.assertEqual(read("stale-26.1-plan.json")["artifacts"], [])
            with self.assertRaises(json.JSONDecodeError):
                json.loads((directory / "invalid-manifest.json").read_text())
            for name in ("version-update.json", "reduced-mod-set.json", "modified-mod.json", "incompatible-schema.json", "unsupported-java.json", "unapproved-host.json", "stale-26.1-plan.json"):
                self.assertEqual((directory / name).read_bytes(), (ROOT / "mock/fixtures" / name).read_bytes())


if __name__ == "__main__":
    unittest.main()

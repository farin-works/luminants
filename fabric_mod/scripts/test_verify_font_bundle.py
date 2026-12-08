import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from verify_font_bundle import FONT_RESOURCES, verify_bundle


class FontBundleValidationTests(unittest.TestCase):
    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.sources = self.root / "sources"
        for name in FONT_RESOURCES:
            path = self.sources / name
            path.parent.mkdir(parents=True, exist_ok=True)
            if name.endswith("ui.json"):
                contents = json.dumps({"providers": [
                    {"type": "ttf", "file": "luminants:inter.ttf"},
                    {"type": "reference", "id": "minecraft:default"},
                ]}).encode()
            elif name.endswith(".ttf"):
                contents = b"\x00\x01\x00\x00test-font"
            else:
                contents = b"font license"
            path.write_bytes(contents)
        self.production = self.root / "production.jar"
        self.embedded = self.root / "embedded.jar"
        self.manifest = self.root / "manifest.json"
        self.make_jar(self.production)
        self.embedded.write_bytes(self.production.read_bytes())
        data = self.production.read_bytes()
        self.manifest.write_text(json.dumps({
            "revision": "luminants-26.2-032", "revisionNumber": 32,
            "minecraft": {"version": "26.2"},
            "mods": [{"id": "luminants", "url": "bundled:luminants",
                      "size": len(data), "sha512": hashlib.sha512(data).hexdigest()}],
        }))

    def make_jar(self, path, omissions=(), replacement=None):
        with ZipFile(path, "w") as packaged:
            for name in FONT_RESOURCES:
                if name not in omissions:
                    data = (replacement[1] if replacement and name == replacement[0]
                            else self.sources.joinpath(name).read_bytes())
                    packaged.writestr(name, data)

    def test_matching_production_embedded_and_manifest(self):
        verify_bundle(self.production, self.sources, self.embedded, self.manifest)

    def test_rejects_missing_font_resource(self):
        self.make_jar(self.production, omissions=(FONT_RESOURCES[1],))
        with self.assertRaisesRegex(ValueError, "exactly one"):
            verify_bundle(self.production, self.sources)

    def test_rejects_stale_definition(self):
        self.make_jar(self.production, replacement=(FONT_RESOURCES[0], b'{}'))
        with self.assertRaisesRegex(ValueError, "Stale"):
            verify_bundle(self.production, self.sources)

    def test_rejects_broken_fallback(self):
        definition = self.sources / FONT_RESOURCES[0]
        definition.write_text('{"providers":[{"type":"ttf","file":"luminants:inter.ttf"},'
                              '{"type":"reference","id":"minecraft:uniform"}]}')
        self.make_jar(self.production)
        with self.assertRaisesRegex(ValueError, "fallback"):
            verify_bundle(self.production, self.sources)

    def test_rejects_embedded_mismatch(self):
        self.embedded.write_bytes(b"old")
        with self.assertRaisesRegex(ValueError, "Invalid JAR"):
            verify_bundle(self.production, self.sources, self.embedded)

    def test_rejects_manifest_pin_mismatch(self):
        manifest = json.loads(self.manifest.read_text())
        manifest["mods"][0]["sha512"] = "0" * 128
        self.manifest.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, "SHA-512"):
            verify_bundle(self.production, self.sources, self.embedded, self.manifest)


if __name__ == "__main__":
    unittest.main()

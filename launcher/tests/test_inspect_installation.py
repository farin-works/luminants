"""Synthetic offline tests for the read-only installation inspector.

No bytes in these fixtures are real Minecraft, Fabric or mod artifacts.
"""

import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))
from inspect_installation import REQUIRED, audit, safe_zip_pack  # noqa: E402


def user_zip(payload: bytes = b'{"pack":{"pack_format":1,"description":"Test pack"}}',
             extra_name: str | None = None) -> bytes:
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w") as archive:
        archive.writestr("pack.mcmeta", payload)
        if extra_name:
            archive.writestr(extra_name, b"synthetic data")
    return stream.getvalue()


class InspectorFixtureTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.game = Path(self.temp.name) / "game"
        (self.game / "mods").mkdir(parents=True)
        (self.game / "resourcepacks").mkdir()
        self.manifest = {"mods": [], "resourcePacks": {"managed": []}}
        for name in sorted(REQUIRED):
            data = ("synthetic:" + name).encode()
            (self.game / "mods" / f"{name}.jar").write_bytes(data)
            self.manifest["mods"].append({"id": name, "size": len(data), "sha512": hashlib.sha512(data).hexdigest()})

    def test_synthetic_clean_installation(self):
        result = audit(self.game, self.manifest)
        self.assertTrue(result["passed"])
        self.assertEqual(result["managedChecked"], len(REQUIRED))

    def test_corrupted_mod_detected(self):
        (self.game / "mods" / "sodium.jar").write_bytes(b"tampered")
        result = audit(self.game, self.manifest)
        self.assertFalse(result["passed"])
        self.assertTrue(any(x.startswith("CORRUPT mods/sodium.jar") for x in result["findings"]))

    def test_unknown_jar_detected_without_moving_it(self):
        unknown = self.game / "mods" / "cheat.jar"
        unknown.write_bytes(b"NOT A REAL JAR")
        result = audit(self.game, self.manifest)
        self.assertIn("UNKNOWN-JAR mods/cheat.jar", result["findings"])
        self.assertEqual(unknown.read_bytes(), b"NOT A REAL JAR")

    def test_missing_mod_detected(self):
        (self.game / "mods" / "lithium.jar").unlink()
        self.assertIn("MISSING mods/lithium.jar", audit(self.game, self.manifest)["findings"])

    def test_valid_user_pack_snapshot_and_preservation(self):
        pack = self.game / "resourcepacks" / "my-user.zip"
        pack.write_bytes(user_zip())
        original = audit(self.game, self.manifest)
        self.assertTrue(original["passed"])
        self.assertEqual(audit(self.game, self.manifest, original["userPacks"])["findings"], [])
        pack.write_bytes(user_zip(extra_name="assets/new.txt"))
        self.assertIn("USER-PACK-CHANGED resourcepacks/my-user.zip", audit(self.game, self.manifest, original["userPacks"])["findings"])

    def test_executable_bundled_inside_resource_pack_is_rejected(self):
        pack = self.game / "resourcepacks" / "invalid.zip"
        pack.write_bytes(user_zip(extra_name="assets/mods/evil.jar"))
        self.assertFalse(audit(self.game, self.manifest)["passed"])
        with self.assertRaises(ValueError):
            safe_zip_pack(pack)

    def test_declared_hash_must_be_full_sha512(self):
        self.manifest["mods"][0]["sha512"] = "0000"
        with self.assertRaisesRegex(ValueError, "SHA-512"):
            audit(self.game, self.manifest)

    @unittest.skipUnless(sys.platform != "win32", "Test filesystem requires standard Unix symlinks")
    def test_symlinks_are_rejected_not_traversed(self):
        (self.game / "mods" / "entity-culling.jar").unlink()
        (self.game / "mods" / "entity-culling.jar").symlink_to("/etc/passwd")
        with self.assertRaisesRegex(ValueError, "Symlink"):
            audit(self.game, self.manifest)


if __name__ == "__main__":
    unittest.main()

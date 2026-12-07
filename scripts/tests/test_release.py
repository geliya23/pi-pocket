import io
import pathlib
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from check_versions import versions
from make_release import make_manifest, validate_server_archive


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        (self.root / "server").mkdir()
        (self.root / "VERSION").write_text("0.1.0\n")
        (self.root / "VERSION_CODE").write_text("1\n")
        (self.root / "server/Cargo.toml").write_text('[package]\nname="test"\nversion="0.1.0"\n')
        (self.root / "android-signing-cert.sha256").write_text("a" * 64)
        (self.root / "pi-pocket-0.1.0.apk").write_bytes(b"test-apk")
        self.archive = self.root / "pi-pocket-server-0.1.0-linux-x86_64-musl.tar.gz"
        self.tar("pi-pocket-server")

    def tar(self, name, kind=tarfile.REGTYPE):
        with tarfile.open(self.archive, "w:gz") as archive:
            entry = tarfile.TarInfo(name)
            entry.type = kind
            entry.size = 4 if kind == tarfile.REGTYPE else 0
            archive.addfile(entry, io.BytesIO(b"test") if entry.size else None)

    def test_versions(self):
        self.assertEqual(versions(self.root), ("0.1.0", 1))

    def test_mismatched_versions(self):
        (self.root / "VERSION").write_text("1.0.0")
        with self.assertRaises(ValueError):
            versions(self.root)

    def test_invalid_codes(self):
        for code in ["0", "-1", "2100000001"]:
            (self.root / "VERSION_CODE").write_text(code)
            with self.assertRaises(ValueError):
                versions(self.root)

    def test_manifest(self):
        manifest = make_manifest(self.root, self.root, "2026-01-01T00:00:00Z")
        self.assertEqual(manifest["repository"], "geliya23/pi-pocket")
        self.assertEqual(manifest["versionCode"], 1)
        self.assertEqual(len(manifest["assets"]), 2)
        for asset in manifest["assets"]:
            self.assertEqual(len(asset["sha256"]), 64)
            self.assertIn("/releases/download/v0.1.0/", asset["url"])

    def test_reject_archive_traversal_and_links(self):
        for name, kind in [("../pi-pocket-server", tarfile.REGTYPE), ("pi-pocket-server", tarfile.SYMTYPE), ("other", tarfile.REGTYPE)]:
            self.tar(name, kind)
            with self.assertRaises(ValueError):
                validate_server_archive(self.archive)

    def test_reject_invalid_certificate(self):
        (self.root / "android-signing-cert.sha256").write_text("placeholder")
        with self.assertRaises(ValueError):
            make_manifest(self.root, self.root)

    def test_reject_empty_apk(self):
        (self.root / "pi-pocket-0.1.0.apk").write_bytes(b"")
        with self.assertRaises(ValueError):
            make_manifest(self.root, self.root)


if __name__ == "__main__":
    unittest.main()

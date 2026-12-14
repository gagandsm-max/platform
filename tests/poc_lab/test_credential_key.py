"""Private credential-store setup controls; no Docker or network access."""
import tempfile
import unittest
from pathlib import Path

import pki
from prepare import add_pki_projection
from projection_permissions import FILES


class CredentialKeyTests(unittest.TestCase):
    def test_fresh_raw_key_private_and_exclusive(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            pki.generate_credential_key(root)
            key = root / "credential-store.key"
            original = key.read_bytes()
            self.assertEqual(32, len(original))
            self.assertEqual(0o600, key.stat().st_mode & 0o777)
            with self.assertRaises(FileExistsError):
                pki.generate_credential_key(root)
            self.assertEqual(original, key.read_bytes())

    def test_key_projection_rejects_corrupt_or_broad_or_symlinked_key(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            target = root / "readers/core"
            target.mkdir(parents=True)
            pki.generate_credential_key(root)
            key = root / "credential-store.key"
            projected = target / key.name
            projected.write_bytes(key.read_bytes())
            projected.chmod(0o600)
            pki.check_credential_key(root)
            projected.write_bytes(b"wrong")
            with self.assertRaises(ValueError):
                pki.check_credential_key(root)
            projected.write_bytes(key.read_bytes())
            projected.chmod(0o644)
            with self.assertRaises(ValueError):
                pki.check_credential_key(root)
            projected.unlink()
            projected.symlink_to(key)
            with self.assertRaises(ValueError):
                pki.check_credential_key(root)

    def test_only_core_receives_key_and_property(self):
        config = {"services": {name: {"volumes": []} for name in
                              ("core", "ui", "sensor-net", "sensor-infra", "sensor-net-02")}}
        add_pki_projection(config, "fixture", Path("/private"), Path("/repo"))
        self.assertEqual("/certs/credential-store.key", config["services"]["core"]["environment"]["PLATFORM_CREDENTIALS_KEY_FILE"])
        matches = [(name, mount) for name, service in config["services"].items()
                   for mount in service.get("volumes", []) if mount.get("target") == "/certs/credential-store.key"]
        self.assertEqual(1, len(matches))
        self.assertEqual("core", matches[0][0])
        self.assertTrue(matches[0][1]["read_only"])
        self.assertEqual("/private/certs/readers/core/credential-store.key", matches[0][1]["source"])
        self.assertEqual(["core"], [role for role, names in FILES.items() if "credential-store.key" in names])


if __name__ == "__main__":
    unittest.main()

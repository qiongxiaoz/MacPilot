import secrets
import tempfile
import unittest
from pathlib import Path

from mac.trust import Device


class DeviceTrust(unittest.TestCase):
    def test_restart_wrong_directory_and_live_revocation(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / 'lab' / 'paired.device'
            phone, key = secrets.token_hex(32), secrets.token_bytes(32)
            device = Device(target, phone)
            self.assertIsNone(device.load())
            device.save(key)
            self.assertEqual(target.stat().st_mode & 0o777, 0o600)
            restarted = Device(target, phone)
            self.assertEqual(restarted.load(), key)
            with self.assertRaises(FileExistsError):
                restarted.save(secrets.token_bytes(32))
            with self.assertRaises(ValueError):
                Device(target, secrets.token_hex(32)).load()
            target.chmod(0o644)
            with self.assertRaises(PermissionError):
                restarted.load()
            target.chmod(0o600)
            restarted.forget()
            self.assertIsNone(device.load())
            self.assertFalse(device.authorized(key))

    def test_enroll_android_restart_without_qr_and_reject_old_invite(self):
        import shutil
        import subprocess
        from mac.online import invitation, seal, unseal
        from mac.enrollment import Challenge
        from cryptography.exceptions import InvalidTag

        if not shutil.which("javac") or not shutil.which("java"):
            self.skipTest("JDK required")
        root = Path(__file__).resolve().parents[1]
        temp, phone = secrets.token_bytes(32), secrets.token_hex(32)
        invite = invitation("https://signal.example.org", phone, temp)
        with tempfile.TemporaryDirectory() as out:
            subprocess.run(["javac", "-d", out, "-sourcepath", "android/src/main/java",
                            "tests/PairingTest.java"], check=True, cwd=root, timeout=20)
            device = Device(Path(out) / 'vault' / 'paired.device', phone)

            def join(challenge, record):
                payload = "\n".join([record, challenge.id, challenge.presence]) + "\n"
                return subprocess.check_output(
                    ["java", "-cp", out, "lab.macpilot.PairingTest", "connect"],
                    text=True, input=payload, timeout=15).splitlines()

            first = Challenge(temp, enrolling=True)
            box, record, auth = join(first, invite)
            self.assertNotIn(temp.hex(), record)
            net, key = first.accept(box)
            self.assertEqual(net, "cellular")
            self.assertNotEqual(key, temp)
            self.assertEqual(unseal(key, first.id, "proof", auth), b"android")
            with self.assertRaises(InvalidTag):
                unseal(temp, first.id, "proof", auth)
            device.save(key)
            restored = Challenge(device.load(), enrolling=False)
            with self.assertRaises(ValueError):
                restored.accept(box)
            with self.assertRaises(ValueError):
                restored.accept(seal(temp, restored.id, "join", b"cellular"))
            again, saved, proof = join(restored, record)
            self.assertTrue(saved == record, "restored record changed")
            self.assertEqual(restored.accept(again), ("cellular", key))
            self.assertEqual(unseal(key, restored.id, "proof", proof), b"android")

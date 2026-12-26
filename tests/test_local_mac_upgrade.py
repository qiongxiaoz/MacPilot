"""All bundles and backups are fake. Never sign, run or modify an installed app."""
import plistlib
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import local_mac_upgrade as upgrade


class MacUpgradeTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.installed = self.root / "Applications" / "MacPilot.app"
        self.app = self.root / "build" / "MacPilot.app"
        self.backups = self.root / "backups"
        self.backups.mkdir()
        self.backup = self.backups / "MacPilot.app"
        self.bundle(self.installed, "0.6.7", "22")
        self.bundle(self.app, "0.6.8", "23")
        self.enterContext(patch.object(upgrade, "_TARGET", self.installed))
        self.enterContext(patch.object(subprocess, "run", self.fake_tool))
        if sys.platform != "darwin":
            self.enterContext(patch.object(upgrade, "_swap", self.fake_swap))
        self.reject = None
        self.requirement = b'identifier "io.github.qiongxiaoz.MacPilot.Host" and anchor apple generic'

    def fake_tool(self, command, **kwargs):
        self.assertFalse(kwargs.get("shell"))
        dest = Path(command[-1])
        self.assertTrue(dest.resolve().is_relative_to(self.root))
        output = b""
        if command[0] == "/usr/bin/ditto":
            source = Path(command[-2])
            self.assertTrue(source.resolve().is_relative_to(self.root))
            shutil.copytree(source, dest, symlinks=True, dirs_exist_ok=True)
        elif command[0] == "/usr/bin/codesign":
            if "-d" in command:
                output = b"designated => " + self.requirement + b"\n"
            else:
                self.assertTrue({"--verify", "--deep", "--strict"}.issubset(command))
                self.assertNotIn("--sign", command)
                if self.reject and self.reject(command, dest):
                    raise subprocess.CalledProcessError(1, command, output=b"private diagnostics")
        else:
            self.fail("Unexpected tool")
        return subprocess.CompletedProcess(command, 0, stdout=output)

    def fake_swap(self, left, right):
        temp = self.root / "swap"
        left.rename(temp)
        right.rename(left)
        temp.rename(right)

    @staticmethod
    def bundle(app, version, build):
        contents = app / "Contents"
        (contents / "MacOS").mkdir(parents=True)
        (contents / "Info.plist").write_bytes(plistlib.dumps(dict(
            CFBundleIdentifier="io.github.qiongxiaoz.MacPilot.Host", CFBundlePackageType="APPL",
            CFBundleExecutable="SkydiveMobile", CFBundleVersion=build,
            CFBundleShortVersionString=version)))
        (contents / "MacOS/SkydiveMobile").write_text(version)
        (contents / "MacOS/SkydiveMobile").chmod(0o755)

    @staticmethod
    def version(app):
        return (app / "Contents/MacOS/SkydiveMobile").read_text()

    def prepare(self):
        prepared = upgrade.prepare_mac(self.app, "0.6.8", self.backups)
        self.addCleanup(prepared.close)
        return prepared

    def test_revoked_at_last_check_does_not_swap(self):
        prepared = self.prepare()
        with patch.object(upgrade, "_swap") as swap, self.assertRaises(RuntimeError):
            prepared.install(lambda: False)
        swap.assert_not_called()
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_prepare_confirms_versions_before_replacing_and_keeps_backup(self):
        prepared = self.prepare()
        self.assertIn("0.6.7", prepared.summary)
        self.assertIn("0.6.8", prepared.summary)
        self.assertEqual(self.version(self.installed), "0.6.7")
        self.assertEqual(self.version(self.backup), "0.6.7")
        prepared.install(lambda: True)
        prepared.close()
        self.assertEqual(self.version(self.installed), "0.6.8")
        self.assertEqual(self.version(self.backup), "0.6.7")
        self.assertEqual(list(self.installed.parent.iterdir()), [self.installed])

    def test_changed_candidate_after_prompt_never_reaches_installation(self):
        prepared = self.prepare()
        (self.app / "Contents/MacOS/SkydiveMobile").write_text("replaced")
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_cancel_preserves_old_app_and_removes_staging(self):
        prepared = self.prepare()
        prepared.close()
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertEqual(self.version(self.installed), "0.6.7")
        self.assertEqual(list(self.installed.parent.iterdir()), [self.installed])

    def test_rejects_wrong_bundle_version_build_and_executable(self):
        path = self.app / "Contents/Info.plist"
        data = plistlib.loads(path.read_bytes())
        for key, bad in (("CFBundleIdentifier", "other"), ("CFBundleVersion", "22"),
                         ("CFBundleShortVersionString", "0.6.9"), ("CFBundleExecutable", "Other")):
            with self.subTest(key=key):
                path.write_bytes(plistlib.dumps({**data, key: bad}))
                with self.assertRaises(RuntimeError):
                    self.prepare()
                self.assertFalse(self.backup.exists())
        for invalid in ("0.6.6", "0.6.8\nunsafe"):
            path.write_bytes(plistlib.dumps({**data, "CFBundleShortVersionString": invalid}))
            with self.assertRaises(RuntimeError):
                upgrade.prepare_mac(self.app, invalid, self.backups)
        path.write_bytes(plistlib.dumps(data))
        (self.app / "Contents/MacOS/SkydiveMobile").unlink()
        with self.assertRaises(RuntimeError):
            self.prepare()

    def test_rejects_untrusted_baseline_or_signer_without_leaking_diagnostics(self):
        for bad in ("anchor trusted", self.requirement.decode()):
            self.reject = lambda command, _: "-R=" + bad in command
            with self.assertRaises(RuntimeError) as error:
                self.prepare()
            self.assertNotIn("private", str(error.exception))
            self.assertFalse(self.backup.exists())
        self.reject = None
        self.requirement = b""
        with self.assertRaises(RuntimeError):
            self.prepare()

    def test_installed_app_changed_while_waiting_is_not_overwritten(self):
        prepared = self.prepare()
        (self.installed / "Contents/a").write_text("external change")
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertTrue((self.installed / "Contents/a").is_file())
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_damaged_backup_prevents_installation(self):
        prepared = self.prepare()
        (self.backup / "Contents/MacOS/SkydiveMobile").write_text("changed")
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_staged_bundle_changed_while_waiting(self):
        prepared = self.prepare()
        staged, = self.installed.parent.glob(".MacPilot-*/MacPilot.app")
        (staged / "Contents/a").write_text("changed")
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_rechecks_trust_before_installation(self):
        prepared = self.prepare()
        self.requirement = b"different"
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        self.assertEqual(self.version(self.installed), "0.6.7")

    def test_failed_post_install_signature_check_restores_original(self):
        prepared = self.prepare()
        self.reject = lambda _, app: app == self.installed and self.version(app) == "0.6.8"
        with self.assertRaises(RuntimeError):
            prepared.install(lambda: True)
        prepared.close()
        self.assertEqual(self.version(self.installed), "0.6.7")
        self.assertEqual(self.version(self.backup), "0.6.7")

    def test_refuses_external_symlinks_and_never_merges_an_old_backup(self):
        link = self.app / "Contents/link"
        link.symlink_to(self.installed)
        with self.assertRaises(RuntimeError):
            self.prepare()
        link.unlink()
        link.symlink_to("MacOS/SkydiveMobile")
        self.backup.mkdir()
        with self.assertRaises(RuntimeError):
            self.prepare()
        self.assertFalse(list(self.backup.iterdir()))

"""Local upgrade checks with a fake SDK. Never contact an actual device."""
from pathlib import Path
from subprocess import CalledProcessError, CompletedProcess, TimeoutExpired
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

from local_android_upgrade import prepare_android


PACKAGE = "io.github.qiongxiaoz.macpilot"


class AndroidUpgradeTest(TestCase):
    def setUp(self):
        scratch = Path(self.enterContext(TemporaryDirectory()))
        self.apk = scratch / "candidate.apk"
        self.apk.write_bytes(b"new")
        self.backup = scratch / "backup"
        self.backup.mkdir()
        self.serial = "USBPhone1234"
        self.transport = "9"
        self.remote = f"package:/data/app/~~AB==/{PACKAGE}-ABC==/base.apk"
        self.phone = b"old"
        self.package = PACKAGE
        self.version = "0.6.7"
        self.code = 22
        self.signer = 'a' * 64
        self.usb = True
        self.adb = []
        self.installs = []
        self.fail_readback = False
        self.enterContext(patch("subprocess.run", side_effect=self.sdk))

    def sdk(self, argv, **options):
        self.assertFalse(options.get("shell"))
        self.assertTrue(Path(argv[0]).is_absolute())
        self.assertEqual(options["cwd"], "/")
        self.assertNotIn(str(self.apk.parent), options["env"]["PATH"])
        cmd, *args = map(str, argv)
        sdk = Path.home() / "Library/Android/sdk"
        self.assertIn(Path(cmd), {Path("/usr/libexec/java_home"), sdk / "platform-tools/adb",
            sdk / "build-tools/36.0.0/aapt2", sdk / "build-tools/36.0.0/apksigner"})
        if cmd.endswith("/java_home"):
            out = "/opt/jdk17"
        elif cmd.endswith("/apksigner"):
            self.assertEqual(args[:2], ["verify", "--print-certs"])
            digest = self.signer if Path(args[-1]).read_bytes() == b"new" else "a" * 64
            out = f"Signer #1 certificate SHA-256 digest: {digest}"
        elif cmd.endswith("/aapt2"):
            new = Path(args[-1]).read_bytes() == b"new"
            package, version, code = (self.package, self.version, self.code) if new else (PACKAGE, "0.6.6", 21)
            out = f"package: name='{package}' versionCode='{code}' versionName='{version}' compileSdkVersion='37'"
        elif cmd.endswith("/adb"):
            self.adb.append(args)
            if args == ["-d", "get-serialno"]:
                if not self.usb:
                    raise CalledProcessError(1, argv)
                out = self.serial
            elif args == ["devices", "-l"]:
                out = ("List of devices attached\nemulator-5554 device model:SDK transport_id:1\n"
                       "10.0.0.2:5555 device model:Wireless transport_id:3\n"
                       f"{self.serial} device usb:1-2 product:p model:Phone_5 transport_id:{self.transport}")
            else:
                self.assertEqual(args[:2], ["-t", self.transport])
                op = args[2:]
                if op == ["shell", "pm", "path", PACKAGE]:
                    out = self.remote
                elif op[0] == "pull":
                    self.assertEqual(op[1], self.remote.removeprefix("package:"))
                    Path(op[2]).write_bytes(self.phone)
                    out = "1 file pulled"
                elif op == ["install", "-r", str(self.apk)]:
                    self.installs.append(op)
                    if not self.fail_readback:
                        self.phone = self.apk.read_bytes()
                    out = "Performing Streamed Install\nSuccess"
                else:
                    self.fail("unexpected device command")
        else:
            self.fail("unexpected executable")
        return CompletedProcess(argv, 0, out + "\n", "")

    def prepare(self):
        return prepare_android(self.apk, "0.6.7", self.backup)

    def test_revoked_at_last_check_does_not_issue_install(self):
        plan = self.prepare()
        with self.assertRaises(RuntimeError):
            plan.install(lambda: False)
        self.assertFalse(self.installs)

    def test_preparation_never_installs_and_approved_update_preserves_backup(self):
        plan = self.prepare()
        self.assertFalse(self.installs)
        for label in ("Phone_5", "0.6.6", "0.6.7"):
            self.assertIn(label, plan.summary)
        self.assertNotIn(self.serial, plan.summary)
        saved = self.backup / "MacPilot-android.apk"
        self.assertEqual(saved.read_bytes(), b"old")
        plan.install(lambda: True)
        self.assertEqual(self.phone, b"new")
        self.assertEqual(saved.read_bytes(), b"old")
        with self.assertRaises(RuntimeError):
            plan.install(lambda: True)
        self.assertEqual(len(self.installs), 1)

    def test_rejects_wrong_package_target_signature_and_downgrades(self):
        for attr, value in [("package", "other.application"), ("version", "9.9.9"),
                            ("signer", "b" * 64), ("code", 21), ("code", 20),
                            ("signer", "not-a-digest"), ("serial", "emulator-5554"),
                            ("remote", self.remote + "\npackage:/data/app/split.apk"),
                            ("remote", "package:/data/app/../../base.apk")]:
            with self.subTest(attr=attr, value=value), patch.object(self, attr, value):
                with TemporaryDirectory() as backup, self.assertRaises(RuntimeError):
                    prepare_android(self.apk, "0.6.7", Path(backup))
        self.assertFalse(self.installs)

    def test_revalidates_target_backup_installed_and_staged_apk(self):
        for changed in ("serial", "transport", "installed", "candidate", "backup"):
            with self.subTest(changed=changed), TemporaryDirectory() as backup:
                self.phone = b"old"
                self.apk.write_bytes(b"new")
                plan = prepare_android(self.apk, "0.6.7", Path(backup))
                if changed == "serial":
                    self.serial = "Other1234"
                elif changed == "transport":
                    self.transport = "4"
                elif changed == "installed":
                    self.phone = b"changed"
                elif changed == "candidate":
                    self.apk.write_bytes(b"changed")
                elif changed == "backup":
                    (Path(backup) / "MacPilot-android.apk").write_bytes(b"changed")
                with self.assertRaises(RuntimeError):
                    plan.install(lambda: True)
        self.assertFalse(self.installs)

    def test_does_not_reuse_backup_or_expose_sdk_errors(self):
        old = self.backup / "MacPilot-android.apk"
        old.write_bytes(b"saved")
        with self.assertRaises(RuntimeError):
            self.prepare()
        self.assertEqual(old.read_bytes(), b"saved")
        with patch("subprocess.run", side_effect=TimeoutExpired("private", 30)):
            with self.assertRaises(RuntimeError) as error:
                self.prepare()
        self.assertNotIn("private", str(error.exception))
        self.assertFalse(self.installs)

    def test_install_success_alone_does_not_prove_upgrade(self):
        self.fail_readback = True
        plan = self.prepare()
        with self.assertRaises(RuntimeError):
            plan.install(lambda: True)
        self.assertEqual(len(self.installs), 1)

    def test_rejects_version_rollback_even_with_higher_build_number(self):
        self.version = "0.6.5"
        with self.assertRaises(RuntimeError):
            prepare_android(self.apk, self.version, self.backup)
        self.assertFalse(self.installs)

    def test_invalid_candidate_never_queries_phone(self):
        for attr, value in [("package", "wrong"), ("version", "broken"),
                            ("signer", "invalid"), ("version", "0.7.0"), ("code", 0)]:
            with self.subTest(attr=attr), patch.object(self, attr, value):
                with self.assertRaises(RuntimeError):
                    self.prepare()
                self.assertFalse(self.adb)

    def test_no_unique_usb_does_not_fall_back_to_wireless_or_emulator(self):
        self.usb = False
        with self.assertRaises(RuntimeError):
            self.prepare()
        self.assertEqual(self.adb, [["-d", "get-serialno"]])

    def test_project_path_cannot_choose_executables_or_server(self):
        env = {"PATH": str(self.apk.parent), "ANDROID_HOME": str(self.apk.parent),
               "ADB_SERVER_SOCKET": "tcp:example.invalid:1234", "JAVA_HOME": str(self.apk.parent)}
        with patch.dict("os.environ", env):
            self.prepare()
        self.assertEqual(self.adb[0], ["-d", "get-serialno"])

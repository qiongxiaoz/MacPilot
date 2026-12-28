"""Local upgrade checks with a fake SDK. Never contact an actual device."""
import ipaddress
from pathlib import Path
from subprocess import CalledProcessError, CompletedProcess, TimeoutExpired
from tempfile import TemporaryDirectory
from types import SimpleNamespace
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
        self.wifi = ""
        self.service = "adb-TestPhone-rAnd42"
        self.endpoint = "10.0.0.2:39143"
        self.mdns = f"{self.service} _adb-tls-connect._tcp {self.endpoint}"
        self.tls_name = self.service + "._adb-tls-connect._tcp"
        self.announcements = []
        lan = SimpleNamespace(name="en0", ips=[SimpleNamespace(ip="10.0.0.2",network_prefix=24)])
        self.enterContext(patch("local_android_upgrade.ifaddr.get_adapters",return_value=[lan]))
        self.enterContext(patch("local_android_upgrade.time.sleep"))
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
                       "10.0.0.2:5555 device model:Wireless transport_id:3\n")
                if self.usb:
                    out += f"{self.serial} device usb:1-2 product:p model:Phone_5 transport_id:{self.transport}\n"
                out += self.wifi
            elif args == ["mdns", "services"]:
                out = "List of discovered mdns services\n" + (self.announcements.pop(0) if self.announcements else self.mdns)
            elif args in (["-t", "15", "get-serialno"], ["-t", "17", "get-serialno"]):
                out = self.tls_name
            else:
                self.assertEqual(args[0], "-t")
                self.assertIn(args[1], (self.transport, "15"))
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

    def wireless(self):
        self.usb = False
        self.wifi = f"{self.tls_name} device product:p model:Phone_5 transport_id:15"

    def test_wireless_is_preferred_and_summary_does_not_reveal_service_or_address(self):
        self.wireless()
        self.usb = True
        plan = self.prepare()
        self.assertIn("Wi-Fi", plan.summary)
        self.assertIn("nd42", plan.summary)
        self.assertNotIn(self.endpoint, plan.summary)
        self.assertNotIn(self.service, plan.summary)
        self.assertFalse(self.installs)
        plan.install(lambda: True)
        self.assertEqual(len(self.installs), 1)
        self.assertEqual(self.phone, b"new")
        self.assertTrue(all(op[:2] == ["-t", "15"] or op in (["devices", "-l"], ["mdns", "services"])
                            for op in self.adb))

    def test_wifi_only_never_uses_usb_or_other_tcp_when_discovery_fails(self):
        with self.assertRaises(RuntimeError):
            prepare_android(self.apk, self.version, self.backup, connection="wifi")
        self.assertFalse(self.installs)
        self.assertTrue(all(op == ["devices", "-l"] for op in self.adb))

    def test_same_paired_transport_survives_mdns_refresh_and_alternate_lan_addresses(self):
        self.wireless()
        address = self.endpoint.split(":")[0]
        other = self.mdns.replace(address, str(ipaddress.IPv4Address(address) + 1))
        self.announcements = ["", "", self.mdns + "\n" + other]
        plan = self.prepare()
        self.mdns = ""
        plan.install(lambda: True)
        self.assertEqual(len(self.installs), 1)
        self.assertFalse(self.announcements)

    def test_numbered_bonjour_aliases_do_not_redirect_the_install(self):
        self.wireless()
        alias = self.wifi.replace(self.service, self.service+" (12)").replace(":15", ":17")
        self.wifi = alias+"\n"+self.wifi
        self.mdns = self.mdns.replace(self.service, self.service+" (13)")
        plan = self.prepare()
        self.mdns = self.mdns.replace("39143", "4321")
        plan.install(lambda: True)
        self.assertIn(["-t","15","install","-r",str(self.apk)],self.adb)
        self.assertFalse(any(op[:2]==["-t","17"] for op in self.adb))

    def test_private_tunnel_is_not_local_wifi(self):
        self.wireless()
        vpn = SimpleNamespace(name="utun0", ips=[SimpleNamespace(ip="10.0.0.2",network_prefix=24)])
        with patch("local_android_upgrade.ifaddr.get_adapters",return_value=[vpn]), self.assertRaises(RuntimeError):
            self.prepare()
        self.assertFalse(self.installs)

    def test_usb_only_keeps_usb_selection_even_when_wifi_is_present(self):
        self.wireless()
        self.usb = True
        plan = prepare_android(self.apk, self.version, self.backup, connection="usb")
        self.assertIn("USB", plan.summary)
        plan.install(lambda: True)
        self.assertIn(["-t", self.transport, "install", "-r", str(self.apk)], self.adb)
        self.assertNotIn(["mdns", "services"], self.adb)

    def test_wireless_discovery_rejects_wrong_service_untrusted_endpoint_and_ambiguous_phones(self):
        self.wireless()
        for attr, value in (
            ("mdns", ""), ("mdns", self.mdns.replace("connect", "pairing")),
            ("mdns", self.mdns.replace(self.endpoint, "example.invalid:4321")),
            ("mdns", self.mdns.replace("39143", "70000")),
            ("mdns", self.mdns + "\n" + self.mdns.replace("39143", "4321")),
            ("wifi", self.wifi + "\n" + self.wifi.replace("Phone-", "Other-").replace(":15", ":17")),
            ("wifi", self.wifi.replace("device", "offline")), ("wifi", self.wifi.replace("device", "unauthorized")),
            ("wifi", self.wifi.replace(":15", ":1")), ("wifi", self.wifi.replace("product:p", "usb:2")),
            ("tls_name", "another-transport"),
        ):
            with self.subTest(field=attr, value=value), patch.object(self, attr, value):
                with self.assertRaises(RuntimeError):
                    self.prepare()
        self.assertFalse(self.installs)
        self.assertFalse(any("pull" in op for op in self.adb))

    def test_wifi_cannot_switch_to_usb_or_new_transport_after_confirmation(self):
        self.wireless()
        self.usb = True
        for attr, value in (("wifi", ""), ("wifi", self.wifi.replace(self.service,self.service+" (2)")),
                            ("tls_name", "other"), ("wifi", self.wifi.replace(":15", ":17"))):
            with self.subTest(field=attr), TemporaryDirectory() as backup:
                plan = prepare_android(self.apk, self.version, Path(backup))
                with patch.object(self, attr, value), self.assertRaises(RuntimeError):
                    plan.install(lambda: True)
        self.assertFalse(self.installs)
        self.assertNotIn(["-d", "get-serialno"], self.adb)

    def test_no_usb_does_not_fall_back_to_plain_tcp_or_emulator(self):
        self.usb = False
        with self.assertRaises(RuntimeError):
            self.prepare()
        self.assertEqual(self.adb[-1], ["-d", "get-serialno"])
        self.assertFalse(any(op[0] == "-t" for op in self.adb))

    def test_project_path_cannot_choose_executables_or_server(self):
        env = {"PATH": str(self.apk.parent), "ANDROID_HOME": str(self.apk.parent),
               "ADB_SERVER_SOCKET": "tcp:example.invalid:1234", "JAVA_HOME": str(self.apk.parent)}
        with patch.dict("os.environ", env):
            self.prepare()
        self.assertIn(["-d", "get-serialno"], self.adb)

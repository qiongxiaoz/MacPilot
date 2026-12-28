"""Exercise upgrade decisions without changing installed software or using device tools."""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

import local_upgrade
from voice_project import Project


class UpgradeConfirmationTest(IsolatedAsyncioTestCase):
    async def test_authentication_failure_is_never_an_approval(self):
        for code in (2, 3, 4):
            proc = Mock(returncode=code, communicate=AsyncMock(return_value=(b"approved\n", None)))
            with patch("asyncio.create_subprocess_exec", return_value=proc), self.assertRaises(RuntimeError):
                await local_upgrade.confirm("Test")

    async def test_only_accept_authenticated_response(self):
        for code, output, accepted in ((0, b"", False), (1, b"approved\n", False),
                                       (0, b"approved\n", True), (0, b"yes", False)):
            proc = Mock(returncode=code, wait=AsyncMock(return_value=code),
                        communicate=AsyncMock(return_value=(output, None)))
            with patch("asyncio.create_subprocess_exec", return_value=proc):
                self.assertEqual(await local_upgrade.confirm("Test"), accepted)

    async def test_confirmation_timeout_kills_prompt(self):
        proc = Mock(returncode=None, communicate=AsyncMock(side_effect=TimeoutError), wait=AsyncMock())
        with patch("asyncio.create_subprocess_exec", return_value=proc):
            self.assertFalse(await local_upgrade.confirm("Test"))
            proc.kill.assert_called_once()
            proc.wait.assert_awaited_once()


class UpgradeTest(IsolatedAsyncioTestCase):
    def setUp(self):
        base = Path(self.enterContext(TemporaryDirectory())).resolve()
        root = base / "Project"
        self.app = root / ".build/macos.ABCD1234/host-root/MacPilot.app"
        self.app.mkdir(parents=True)
        (self.app.parents[1] / "MacPilot-0.6.8-arm64.zip").touch()
        self.apk = root / "android/app/build/outputs/apk/debug/app-debug.apk"
        self.apk.parent.mkdir(parents=True)
        self.apk.write_bytes(b"local fixture")
        self.project = Project.select(str(root))
        self.backups = base / "backups"
        self.enterContext(patch.object(local_upgrade, "BACKUPS", self.backups))
        self.confirm = self.enterContext(patch.object(local_upgrade, "confirm", new_callable=AsyncMock))
        self.mac = self.enterContext(patch.object(local_upgrade, "prepare_mac"))
        self.android = self.enterContext(patch.object(local_upgrade, "prepare_android"))
        self.mac.return_value.summary = "Mac 1 to 2"
        self.android.return_value.summary = "Phone 1 to 2"
        self.args = dict(target="both", version="0.6.8")
        self.authorized = Mock(return_value=True)

    async def execute(self):
        return await local_upgrade.run(self.project, self.args, self.authorized)

    def test_only_installed_host_and_macpilot_checkout(self):
        helper = self.backups.parent / "confirm-upgrade"
        helper.touch(mode=0o700)
        host = helper.parent / "RelayHost.app/Contents/MacOS/RelayHost"
        with (patch.object(local_upgrade, "HELPER", helper), patch("sys.frozen", True, create=True),
              patch("sys.executable", str(host))):
            for name in ("mac/App/Info.plist", "android/app/build.gradle"):
                file = self.project.root / name
                file.parent.mkdir(parents=True, exist_ok=True)
                file.touch()
            self.assertFalse(local_upgrade.available(self.project))
            (self.project.root / "mac/App/CodexProjects.swift").touch()
            (self.project.root / "codex_voice.py").touch()
            self.assertTrue(local_upgrade.available(self.project))
            helper.chmod(0o600)
            self.assertFalse(local_upgrade.available(self.project))

    async def test_denied_is_not_approval_and_does_not_persist(self):
        self.confirm.return_value = False
        self.assertEqual(await self.execute(), "declined")
        self.mac.return_value.install.assert_not_called()
        self.android.return_value.install.assert_not_called()
        self.mac.return_value.close.assert_called_once()
        self.confirm.return_value = True
        self.assertEqual(await self.execute(), "completed")
        self.assertEqual(self.confirm.await_count, 2)
        self.mac.return_value.install.assert_called_once()
        self.android.return_value.install.assert_called_once()
        self.assertIn("Phone 1 to 2", self.confirm.await_args.args[0])
        self.assertIn("Mac 1 to 2", self.confirm.await_args.args[0])

    async def test_no_paths_commands_or_other_targets(self):
        for invalid in (dict(target="production"), dict(version="0.6.8; id"), dict(file="/tmp"),
                        dict(android_connection="wifi"), dict(transport="1"), dict(address="example.invalid"),
                        dict(version=3), dict(command="echo"), dict(target="both ", version="1.0.0")):
            self.assertEqual(await local_upgrade.run(self.project, self.args | invalid, self.authorized), "failed")
        self.assertFalse(self.backups.exists())
        self.android.assert_not_called()
        self.mac.assert_not_called()
        self.confirm.assert_not_called()

    async def test_local_wifi_only_request_preserves_device_confirmation(self):
        self.confirm.return_value = True
        result = await local_upgrade.run(self.project, self.args | dict(target="android"),
                                         self.authorized, android_connection="wifi")
        self.assertEqual(result, "completed")
        self.assertEqual(self.android.call_args.kwargs, {"connection": "wifi"})
        self.confirm.assert_awaited_once_with("Phone 1 to 2")
        self.android.return_value.install.assert_called_once()
        self.mac.assert_not_called()

    async def test_either_preflight_failure_blocks_both(self):
        self.android.side_effect = RuntimeError("wrong signer")
        self.assertEqual(await self.execute(), "failed")
        self.confirm.assert_not_called()
        self.mac.return_value.install.assert_not_called()
        self.mac.return_value.close.assert_called_once()

    async def test_choose_matching_finished_host_build(self):
        self.args["target"] = "mac"
        self.confirm.return_value = False
        other = self.project.root / ".build/macos.98765432"
        (other / "host-root/MacPilot.app").mkdir(parents=True)
        (other / "MacPilot-0.6.9-arm64.zip").touch()
        (self.project.root / ".build/macos.87654321").mkdir()
        self.assertEqual(await self.execute(), "declined")
        self.assertEqual(self.mac.call_args.args[0], self.app)

    async def test_revoking_while_prompt_open_blocks_both(self):
        async def revoke(summary):
            self.authorized.return_value = False
            return True
        self.confirm.side_effect = revoke
        self.assertEqual(await self.execute(), "declined")
        self.mac.return_value.install.assert_not_called()
        self.android.return_value.install.assert_not_called()

    async def test_recheck_during_worker_runs_on_host_loop(self):
        import asyncio
        loop = asyncio.get_running_loop()
        def check():
            self.assertIs(loop, asyncio.get_running_loop())
            return True
        def install(recheck):
            self.assertTrue(recheck())
            self.authorized.side_effect = None
            self.authorized.return_value = False
            self.assertFalse(recheck())
            raise RuntimeError("revoked")
        self.authorized.side_effect = check
        self.confirm.return_value = True
        self.mac.return_value.install.side_effect = install
        self.assertEqual(await self.execute(), "failed")
        self.android.return_value.install.assert_not_called()

    async def test_explicit_target_and_partial_update(self):
        self.confirm.return_value = True
        self.android.return_value.install.side_effect = RuntimeError("disconnected")
        self.args["target"] = "mac"
        self.assertEqual(await self.execute(), "completed")
        self.android.assert_not_called()
        self.args["target"] = "both"
        self.assertEqual(await self.execute(), "partial")

    async def test_no_symlink_to_unrelated_artifact(self):
        outside = self.backups.parent / "unrelated.apk"
        self.apk.rename(outside)
        self.apk.symlink_to(outside)
        self.args["target"] = "android"
        self.assertEqual(await self.execute(), "failed")
        self.android.assert_not_called()
        self.confirm.assert_not_called()

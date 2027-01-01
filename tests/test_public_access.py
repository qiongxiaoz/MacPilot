"""The native Mac UI controls remote discovery through its private stdio pipe."""
import asyncio
from contextlib import redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import secrets
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import desktop
from direct_host import DirectHost
from mac.trust import Device
from relay import Host
from signaling.rendezvous import credentials, provision


class PublicAccess(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.host = Host("https://example.test", SimpleNamespace(state_dir=None), lambda: False)
        self.devices = self.host.auth.devices
        self.addCleanup(self.devices.db.close)
        self.pub = secrets.token_bytes(65)
        self.devices.remember(self.pub)
        self.fp = self.devices.fingerprint(self.pub)
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        provision(folder / "directory.auth")
        _, phone = credentials(folder / "directory.auth")
        self.binding = Device(folder / (hashlib.sha256(self.pub).hexdigest() + ".device"), phone)
        self.binding.save(secrets.token_bytes(32))
        self.host.direct = DirectHost(self.host, desktop.emit, folder)
        await self.host.direct.reconcile()
        self.addAsyncCleanup(self.host.direct.stop)

    async def submit(self, *commands):
        read, write = os.pipe()
        with os.fdopen(write, "wb") as pipe:
            pipe.write(("\n".join((*commands, "stop")) + "\n").encode())
        output = io.StringIO()
        with os.fdopen(read, "rb") as source, redirect_stdout(output), \
                patch("sys.stdin", SimpleNamespace(buffer=source)):
            await asyncio.wait_for(desktop.commands(self.host, "", None, None), 2)
        return [json.loads(line) for line in output.getvalue().splitlines()
                if json.loads(line).get("event") == "p2p_grants"]

    async def test_discovery_uses_the_same_state_directory_as_the_pairing_registry(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        host = Host("https://example.test", SimpleNamespace(state_dir=folder), lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        direct = DirectHost(host, desktop.emit)
        # Check the path before allowing any reconciliation or file access.
        self.assertTrue(direct.folder == folder / "Direct")
        await direct.reconcile()
        self.assertFalse(direct.granted())
        self.assertIsNotNone(self.binding.load())

    async def test_revoke_while_off_only_removes_public_binding_and_requires_exact_id(self):
        events = await self.submit("p2p-revoke " + self.fp[:5], "p2p-revoke " + self.fp)
        self.assertEqual([(e["devices"], e["failed"]) for e in events], [([self.fp], True), ([], False)])
        self.assertTrue(self.devices.known(self.pub))
        self.assertIsNone(self.binding.load())

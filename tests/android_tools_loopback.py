"""Local-only fixture for ToolsLoopback. Start from repo root with python -m tests.android_tools_loopback."""
import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch

from aiohttp import web

from pilot import Pilot
from relay import Host


async def main():
    with TemporaryDirectory() as home, patch.object(Path, "home", return_value=Path(home)):
        folder = Path(home) / "MacPilot Share"
        folder.mkdir()
        (folder / "transfer-test.txt").write_text("fixture")
        opts = SimpleNamespace(state_dir=None, tools_only=True, audio="off")
        host = Host("http://127.0.0.1:18864", opts, lock_probe=lambda: False)
        host.auth.token = "x" * 32
        host.files_enabled = True
        responses = {
            "status": dict(host="Test", apps=[dict(name="LoopbackEditor", id="sample")]),
            "processes": dict(processes=[dict(name="LoopbackWorker", pid=23, rss=1, cpu=2)]),
        }

        def respond(event, **fields):
            result = responses.get(fields["action"], {"error": "disabled"})
            asyncio.get_running_loop().call_soon(pilot.finish, fields["request"], result)

        pilot = Pilot(host, respond)
        host.pilot_handler = pilot.request
        runner = web.AppRunner(host.app())
        await runner.setup()
        try:
            await web.TCPSite(runner, "127.0.0.1", 18864).start()
            print("Ready for emulator", flush=True)
            await asyncio.sleep(120)
        finally:
            await runner.cleanup()
            host.auth.devices.db.close()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass

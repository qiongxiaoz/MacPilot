"""One local MacPilot update. Never evaluate a command, path or URL from a caller."""
import asyncio
from contextlib import ExitStack
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile

from local_android_upgrade import prepare_android
from local_mac_upgrade import prepare_mac

BACKUPS = Path.home() / "Library/Application Support/MacPilot/UpgradeBackups"
HELPER = Path("/Applications/MacPilot.app/Contents/Helpers/confirm-upgrade")
APK = "android/app/build/outputs/apk/debug/app-debug.apk"
TOOL = dict(
    type="function", name="request_macpilot_upgrade",
    description="Request a one-time local upgrade of MacPilot after explicit user authorization. "
                "Requires matching local builds, backups and approval on this Mac. No publishing.",
    inputSchema=dict(type="object", additionalProperties=False, required=["target", "version"],
                     properties=dict(target=dict(type="string", enum=["mac", "android", "both"]),
                                     version=dict(type="string", description="Target release, e.g. 0.6.8"))))


def available(project):
    # The confirmation program is part of the installed host, never the writable project.
    return bool(project and getattr(sys, "frozen", False)
                and Path(sys.executable).resolve() == HELPER.parent / "RelayHost.app/Contents/MacOS/RelayHost"
                and HELPER.is_file() and not HELPER.is_symlink() and os.access(HELPER, os.X_OK)
                and (project.root / "codex_voice.py").is_file()
                and (project.root / "mac/App/CodexProjects.swift").is_file()
                and (project.root / "mac/App/Info.plist").is_file()
                and (project.root / "android/app/build.gradle").is_file())


def valid(args):
    return (isinstance(args, dict) and set(args) == {"target", "version"}
            and args["target"] in ("mac", "android", "both")
            and isinstance(args["version"], str)
            and re.fullmatch(r"[0-9]{1,4}\.[0-9]{1,4}\.[0-9]{1,4}", args["version"]) is not None)


async def confirm(summary):
    proc = await asyncio.create_subprocess_exec(
        str(HELPER), summary, cwd="/", stdin=asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
        env={"PATH": "/usr/bin:/bin", "HOME": str(Path.home())})
    try:
        # A normal GUI quit may also exit with code zero.
        response, _ = await asyncio.wait_for(proc.communicate(), 90)
        if proc.returncode in (2, 3, 4):
            raise RuntimeError("Mac authentication unavailable, interrupted or unsuccessful.")
        return proc.returncode == 0 and response == b"approved\n"
    except TimeoutError:
        return False
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()


def _prepare(root, target, version, backup, scratch, stack, android_connection):
    plans = []
    if target in ("mac", "both"):
        # HOST_ONLY builds write a versioned ZIP after tests and signing. Use
        # it only to locate the build. Verify the actual app independently.
        build = root / ".build"
        if build.resolve(strict=True) != build:
            raise ValueError
        outputs = (p / f"MacPilot-{version}-arm64.zip" for p in build.iterdir()
                   if re.fullmatch(r"macos\.[A-Za-z0-9]{8}", p.name)
                   and not p.is_symlink() and p.is_dir())
        archive = max((p for p in outputs if not p.is_symlink() and p.is_file()),
                      key=lambda p: p.stat().st_mtime_ns)
        app = archive.parent / "host-root/MacPilot.app"
        if app.resolve(strict=True) != app:
            raise ValueError
        mac = prepare_mac(app, version, backup)
        stack.callback(mac.close)
        plans.append(mac)
    if target in ("android", "both"):
        apk = root / APK
        if apk.resolve(strict=True) != apk or not apk.is_file():
            raise ValueError
        copy = scratch / "app-debug.apk"
        with os.fdopen(os.open(apk, os.O_RDONLY | os.O_NOFOLLOW), "rb") as src, copy.open("xb") as dst:
            shutil.copyfileobj(src, dst)
        plans.append(prepare_android(copy, version, backup, connection=android_connection))
    return plans


async def _work(fn, *args):
    # Do not tear down staging while a worker is copying or verifying an app.
    task = asyncio.create_task(asyncio.to_thread(fn, *args))
    try:
        return await asyncio.shield(task)
    except asyncio.CancelledError:
        await asyncio.gather(task, return_exceptions=True)
        raise


async def run(project, args, authorized, *, android_connection="auto"):
    # The local caller can narrow discovery. Never accept a device, address or
    # transport identifier from voice tool arguments or a remote phone.
    if not valid(args) or not authorized() or not project.valid():
        return "failed"
    loop = asyncio.get_running_loop()
    owner = asyncio.current_task()

    async def still_authorized():
        # The host's pairing database belongs to the event-loop thread.
        return not owner.cancelling() and authorized() and project.valid()

    def recheck():
        return asyncio.run_coroutine_threadsafe(still_authorized(), loop).result(timeout=5)

    completed = 0
    keep_backup = False
    try:
        BACKUPS.mkdir(parents=True, exist_ok=True, mode=0o700)
        if BACKUPS.resolve(strict=True) != BACKUPS or BACKUPS.is_relative_to(project.root):
            return "failed"
        with ExitStack() as stack:
            backup = tempfile.TemporaryDirectory(prefix="previous-", dir=BACKUPS, delete=False)
            stack.callback(lambda: None if keep_backup else backup.cleanup())
            scratch = stack.enter_context(tempfile.TemporaryDirectory())
            plans = await _work(_prepare, project.root, args["target"], args["version"],
                                Path(backup.name), Path(scratch), stack, android_connection)
            summary = "\n".join(p.summary for p in plans)
            if not authorized() or not await confirm(summary):
                return "declined"
            for plan in plans:  # Mac first. Updating the calling phone may end the call.
                if not authorized() or not project.valid():
                    return "partial" if completed else "declined"
                keep_backup = True
                await _work(plan.install, recheck)
                completed += 1
            return "completed"
    except (OSError, ValueError, RuntimeError):
        return "partial" if completed else "failed"

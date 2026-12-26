"""Prepare a trusted MacPilot update without launching either app or any build script."""
import ctypes
from dataclasses import dataclass, field
import hashlib
import os
from pathlib import Path
import plistlib
import re
import stat
import subprocess
from tempfile import TemporaryDirectory


_TARGET = Path("/Applications/MacPilot.app")
_BUNDLE = "io.github.qiongxiaoz.MacPilot.Host"


def _run(*args):
    return subprocess.run(args, check=True, cwd="/", timeout=90, stdin=subprocess.DEVNULL,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          env={"PATH": "/usr/bin:/bin", "LC_ALL": "C"}).stdout


def _verify(app, requirement):
    _run("/usr/bin/codesign", "--verify", "--strict", "--deep", "-R=" + requirement, app)


def _requirement():
    _verify(_TARGET, "anchor trusted")
    output = _run("/usr/bin/codesign", "-d", "-r-", _TARGET).decode()
    matches = re.findall(r"^(?:# )?designated => (.+)$", output, re.M)
    if len(matches) != 1 or not matches[0].strip():
        raise ValueError
    return matches[0]


def _digest(app):
    """Include unsigned changes too. PyInstaller uses internal, relative framework links."""
    digest = hashlib.sha256()
    def visit(folder):
        for child in sorted(folder.iterdir()):
            mode = child.lstat().st_mode
            digest.update(os.fsencode(child.relative_to(app)) + b"\0" + str(mode).encode() + b"\0")
            if stat.S_ISDIR(mode):
                visit(child)
            elif stat.S_ISREG(mode):
                with child.open("rb") as file:
                    digest.update(hashlib.file_digest(file, "sha256").digest())
            elif stat.S_ISLNK(mode):
                link = os.readlink(child)
                if os.path.isabs(link) or not child.resolve(strict=True).is_relative_to(app):
                    raise ValueError
                digest.update(os.fsencode(link) + b"\0")
            else:
                raise ValueError
    visit(app)
    return digest.digest()


def _inspect(app):
    if app.name != "MacPilot.app" or not app.is_dir() or app.is_symlink():
        raise ValueError
    info = app / "Contents/Info.plist"
    executable = app / "Contents/MacOS/SkydiveMobile"
    if (not info.is_file() or info.resolve(strict=True) != info or info.stat().st_size > 1024 * 1024
            or not executable.is_file() or executable.resolve(strict=True) != executable
            or not os.access(executable, os.X_OK)):
        raise ValueError
    with info.open("rb") as file:
        data = plistlib.load(file)
    version, build = data["CFBundleShortVersionString"], data["CFBundleVersion"]
    if (data["CFBundleIdentifier"] != _BUNDLE or data["CFBundlePackageType"] != "APPL"
            or data["CFBundleExecutable"] != "SkydiveMobile"
            or not re.fullmatch(r"[0-9]{1,8}\.[0-9]{1,8}\.[0-9]{1,8}", version)
            or not re.fullmatch(r"[1-9][0-9]{0,9}", build)):
        raise ValueError
    return version, int(build), _digest(app)


def _swap(left, right):
    # Darwin renamex_np with RENAME_SWAP. Never fall back to a non-atomic move.
    swap = ctypes.CDLL("/usr/lib/libSystem.B.dylib").renamex_np
    swap.argtypes = (ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint)
    swap.restype = ctypes.c_int
    if swap(os.fsencode(left), os.fsencode(right), 0x2):
        raise OSError


@dataclass(repr=False)
class PreparedMac:
    summary: str
    _stage: TemporaryDirectory
    _requirement: str
    _app: Path
    _backup: Path
    _old: tuple[str, int, bytes]
    _new: tuple[str, int, bytes]
    _used: bool = field(default=False, init=False)

    def install(self, recheck) -> None:
        if self._used:
            raise RuntimeError("Mac upgrade confirmation already used.")
        self._used = True
        staged = Path(self._stage.name) / "MacPilot.app"
        try:
            if _requirement() != self._requirement:
                raise ValueError
            _verify(self._backup, "anchor trusted")
            _verify(self._app, self._requirement)
            _verify(staged, self._requirement)
            if (_inspect(self._backup) != self._old or _inspect(self._app) != self._new
                    or _inspect(staged) != self._new or _inspect(_TARGET) != self._old):
                raise ValueError
            if not recheck():
                raise RuntimeError("Upgrade authorization expired.")
            _swap(staged, _TARGET)
            try:
                _verify(_TARGET, self._requirement)
                if _inspect(_TARGET) != self._new or _inspect(staged) != self._old:
                    raise ValueError
            except Exception:
                _swap(staged, _TARGET)
                raise
        except Exception:
            raise RuntimeError("Mac upgrade could not be verified.") from None

    def close(self) -> None:
        self._used = True
        try:
            self._stage.cleanup()
        except Exception:
            raise RuntimeError("Mac staging cleanup failed.") from None


def prepare_mac(app: Path, version: str, backup_dir: Path) -> PreparedMac:
    """Prepare a private same-volume copy and save the old signed bundle before confirmation."""
    stage = None
    try:
        old = _inspect(_TARGET)
        new = _inspect(app)
        if (new[0] != version or new[1] <= old[1]
                or tuple(map(int, new[0].split("."))) < tuple(map(int, old[0].split(".")))):
            raise ValueError
        requirement = _requirement()
        _verify(app, requirement)
        backup = backup_dir / "MacPilot.app"
        if (backup_dir.resolve(strict=True) != backup_dir or not backup_dir.is_dir()
                or backup_dir.is_relative_to(app) or backup_dir.is_relative_to(_TARGET)
                or backup.exists() or backup.is_symlink()):
            raise ValueError
        stage = TemporaryDirectory(prefix=".MacPilot-", dir=_TARGET.parent, ignore_cleanup_errors=True)
        staged = Path(stage.name) / "MacPilot.app"
        _run("/usr/bin/ditto", app, staged)
        _verify(staged, requirement)
        backup.mkdir(mode=0o700)
        _run("/usr/bin/ditto", _TARGET, backup)
        _verify(backup, "anchor trusted")
        if _inspect(staged) != new or _inspect(backup) != old:
            raise ValueError
        summary = f"MacPilot {old[0]} ({old[1]}) -> {new[0]} ({new[1]})"
        return PreparedMac(summary, stage, requirement, app, backup, old, new)
    except Exception:
        if stage is not None:
            stage.cleanup()
        raise RuntimeError("MacPilot signature, version or backup check failed.") from None

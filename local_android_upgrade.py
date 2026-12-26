"""Update only an existing, matching MacPilot APK on a single USB phone."""
from dataclasses import dataclass, field
import hashlib
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory


PACKAGE = "io.github.qiongxiaoz.macpilot"
SDK = Path.home() / "Library/Android/sdk"
ADB = SDK / "platform-tools/adb"
BUILD = SDK / "build-tools/36.0.0"


def _run(*argv, java=None, timeout=30):
    # Do not inherit adb server, Java options or tools from the selected project.
    env = {"HOME": str(Path.home()), "PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "LC_ALL": "C"}
    if java:
        env.update(JAVA_HOME=java, PATH=f"{java}/bin:" + env["PATH"])
    try:
        return subprocess.run(argv, check=True, text=True, encoding="utf-8", errors="replace",
                              env=env, cwd="/", timeout=timeout, stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL).stdout.strip()
    except (OSError, subprocess.SubprocessError, ValueError):
        raise RuntimeError("Android SDK, JDK 17 or USB device check failed.") from None


def _device():
    # -d selects a unique USB device, even with other TCP devices attached.
    serial = _run(ADB, "-d", "get-serialno")
    rows = [line.split() for line in _run(ADB, "devices", "-l").splitlines()
            if line.split()[:2] == [serial, "device"]]
    if (len(rows) != 1 or serial.startswith("emulator-") or serial == "unknown" or "_adb-tls-" in serial
            or not re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", serial)):
        raise RuntimeError("Connect exactly one authorized USB phone.")
    props = dict(part.split(":", 1) for part in rows[0][2:] if ":" in part)
    model, transport = props.get("model", ""), props.get("transport_id", "")
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", model) or not re.fullmatch(r"[1-9][0-9]*", transport):
        raise RuntimeError("Cannot verify USB target.")
    return serial, model, transport


def _pull(transport, destination):
    prefix = (ADB, "-t", transport)
    source = _run(*prefix, "shell", "pm", "path", PACKAGE)
    # Refuse split, absent and system packages. Never pull app data.
    if not re.fullmatch(r"package:/data/app/(?:~~[a-zA-Z0-9_=-]+/)?" + re.escape(PACKAGE)
                        + r"-[a-zA-Z0-9_=-]+/base\.apk", source):
        raise RuntimeError("An existing single MacPilot APK is required.")
    _run(*prefix, "pull", source.removeprefix("package:"), destination, timeout=90)


def _inspect(apk, java):
    manifest = _run(BUILD / "aapt2", "dump", "badging", apk)
    info = re.match(r"package: name='([^']+)' versionCode='([0-9]{1,10})' "
                    r"versionName='([0-9]{1,8}\.[0-9]{1,8}\.[0-9]{1,8})'", manifest)
    if (not info or info[1] != PACKAGE or not 0 < int(info[2]) <= 2_100_000_000
            or " split=" in manifest.splitlines()[0]):
        raise RuntimeError("Expected a standalone MacPilot Android package.")
    certs = _run(BUILD / "apksigner", "verify", "--print-certs", apk, java=java)
    digests = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([a-f0-9]{64})$", certs, re.M)
    if len(digests) != 1:
        raise RuntimeError("Cannot verify single APK signer.")
    return info[3], int(info[2]), digests[0]


def _digest(path):
    if path.is_symlink() or not path.is_file():
        raise RuntimeError("Expected a private APK file.")
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").digest()


@dataclass(repr=False)
class PreparedAndroid:
    summary: str
    _device_id: tuple[str, str, str]
    _apk: Path
    _backup: Path
    _candidate_hash: bytes
    _installed_hash: bytes
    _used: bool = field(default=False, init=False)

    def install(self, recheck) -> None:
        """The caller must obtain a fresh confirmation of this specific plan."""
        if self._used:
            raise RuntimeError("Upgrade confirmation already used.")
        self._used = True
        transport = self._device_id[2]
        try:
            with TemporaryDirectory() as tmp:
                check = Path(tmp) / "check.apk"
                if _device() != self._device_id:
                    raise RuntimeError("USB device changed.")
                _pull(transport, check)
                if (_digest(check) != self._installed_hash or _digest(self._backup) != self._installed_hash
                        or _digest(self._apk) != self._candidate_hash or _device() != self._device_id):
                    raise RuntimeError("Device, backup or package changed after confirmation.")
                if not recheck():
                    raise RuntimeError("Upgrade authorization expired.")
                result = _run(ADB, "-t", transport, "install", "-r", self._apk, timeout=120)
                if "Success" not in result.splitlines() or _device() != self._device_id:
                    raise RuntimeError("Android installation could not be confirmed.")
                _pull(transport, Path(tmp) / "updated.apk")
                if _digest(Path(tmp) / "updated.apk") != self._candidate_hash:
                    raise RuntimeError("Installed Android package differs from the approved APK.")
        except OSError:
            raise RuntimeError("Android upgrade file check failed.") from None


def prepare_android(apk: Path, version: str, backup_dir: Path) -> PreparedAndroid:
    """Inspect a privately staged build and save the installed APK before prompting."""
    try:
        java = _run("/usr/libexec/java_home", "-v", "17", "-F")
        if not java.startswith("/") or ":" in java or "\n" in java:
            raise RuntimeError("JDK 17 is required.")
        digest = _digest(apk)
        new, code, signer = _inspect(apk, java)
        if new != version:
            raise RuntimeError("Unexpected Android target version.")
        device = _device()
        serial, model, transport = device
        backup = backup_dir / "MacPilot-android.apk"
        backup.touch(mode=0o600, exist_ok=False)
        _pull(transport, backup)
        old, old_code, old_signer = _inspect(backup, java)
        if (signer != old_signer or code <= old_code
                or tuple(map(int, new.split("."))) < tuple(map(int, old.split(".")))):
            raise RuntimeError("APK signer mismatch or not a newer Android build.")
        summary = f"Android USB · {model} (…{serial[-4:]}) · {old} ({old_code}) → {new} ({code})"
        return PreparedAndroid(summary, device, apk, backup, digest, _digest(backup))
    except OSError:
        raise RuntimeError("Could not prepare Android package backup.") from None

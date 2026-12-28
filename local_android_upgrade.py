"""Update one existing MacPilot APK over paired wireless debugging or USB."""
from dataclasses import dataclass, field
import hashlib
import ipaddress
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
import time

import ifaddr

from lan import private_ip


PACKAGE = "io.github.qiongxiaoz.macpilot"
SDK = Path.home() / "Library/Android/sdk"
ADB = SDK / "platform-tools/adb"
BUILD = SDK / "build-tools/36.0.0"
TLS_SERVICE = "_adb-tls-connect._tcp"
# Bonjour can rename a service by appending " (2)", " (3)", etc.
INSTANCE = re.compile(r"(adb-[A-Za-z0-9_.-]{1,128})(?: \([1-9][0-9]{0,5}\))?")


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
        raise RuntimeError("Android SDK, JDK 17 or device check failed.") from None


@dataclass(frozen=True, repr=False)
class _Device:
    serial: str
    model: str
    transport: str
    connection: str

    def verify(self):
        if _device(self.connection, pinned=self) != self:
            raise RuntimeError("Android device or connection changed.")


def _on_lan(host):
    if not private_ip(host):
        return False
    address = ipaddress.IPv4Address(host)
    return any(address in ipaddress.IPv4Network((ip.ip, ip.network_prefix), strict=False)
               for adapter in ifaddr.get_adapters() if adapter.name.startswith("en")
               for ip in adapter.ips if isinstance(ip.ip, str) and private_ip(ip.ip))


def _instance(name):
    match = INSTANCE.fullmatch(name)
    if not match:
        raise RuntimeError("Invalid wireless debugging identity.")
    return match[1]


def _wifi_name(serial):
    return serial.removesuffix(".").removesuffix("." + TLS_SERVICE)


def _check_lan(identity):
    # Discovery only. Never connect to an address supplied by a project or
    # use a changing DNS record to redirect an approved installation.
    for attempt in range(16):
        ports = set()
        for line in _run(ADB, "mdns", "services").splitlines():
            fields = line.rsplit(None, 2)
            if len(fields) != 3 or fields[1].rstrip(".") != TLS_SERVICE:
                continue
            match = INSTANCE.fullmatch(fields[0].strip())
            if not match or match[1] != identity:
                continue
            host, _, port = fields[2].partition(":")
            if not _on_lan(host) or not re.fullmatch(r"[1-9][0-9]{0,4}", port) or not 1024 <= int(port) <= 65535:
                raise RuntimeError("Expected a LAN wireless debugging address.")
            ports.add(port)
        if len(ports) == 1:
            return
        if ports or attempt == 15:
            raise RuntimeError("Cannot verify a unique wireless debugging service.")
        time.sleep(.35)


def _online():
    rows = []
    for line in _run(ADB, "devices", "-l").splitlines():
        match = re.fullmatch(r"(.+?)\s+device\s+(.+)", line)
        if match:
            rows.append((match[1], *match[2].split()))
    return rows


def _device(connection="auto", *, discover=False, pinned=None):
    if connection not in ("auto", "wifi", "usb"):
        raise RuntimeError("Invalid Android connection type.")
    attempts = 7 if discover and connection != "usb" else 1
    for attempt in range(attempts):
        rows = _online()
        wifi = [row for row in rows if row[0].removesuffix(".").endswith("." + TLS_SERVICE)]
        if wifi or attempt == attempts - 1 or (connection == "auto" and any(
                field.startswith("usb:") for row in rows for field in row[1:])):
            break
        time.sleep(.4)
    wireless = connection == "wifi" or (connection == "auto" and bool(wifi))
    if wireless:
        identities = {_instance(_wifi_name(r[0])) for r in wifi}
        models = {field for r in wifi for field in r[1:] if field.startswith("model:")}
        if (len(identities) != 1 or len(models) != 1 or
                any(field.startswith("usb:") for r in wifi for field in r[1:])):
            raise RuntimeError("Connect exactly one paired wireless debugging phone.")
        identity = identities.pop()
        if pinned is None:
            _check_lan(identity)
            # The original transport generally outlives its numbered aliases.
            adb_name = min((r[0] for r in wifi), key=lambda name: (len(name), name))
        else:
            # The actual TLS transport, not mDNS, owns the connection. During
            # backup/confirmation, advertisements can expire or change ports.
            adb_name = pinned.serial
    else:
        adb_name = _run(ADB, "-d", "get-serialno")
        if (adb_name.startswith("emulator-") or adb_name == "unknown" or "_adb-tls-" in adb_name
                or not re.fullmatch(r"[A-Za-z0-9_.-]{1,128}", adb_name)):
            raise RuntimeError("Connect exactly one authorized USB phone.")
    chosen = [r for r in rows if r[0] == adb_name]
    if len(chosen) != 1:
        raise RuntimeError("Android connection no longer unique or available.")
    props = dict(part.split(":", 1) for part in chosen[0][1:] if ":" in part)
    model, transport = props.get("model", ""), props.get("transport_id", "")
    if (not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", model) or not re.fullmatch(r"[1-9][0-9]*", transport)
            or sum("transport_id:" + transport in other[1:] for other in rows) != 1):
        raise RuntimeError("Cannot verify Android target.")
    target = _Device(adb_name, model, transport, "wifi" if wireless else "usb")
    if pinned is not None and target != pinned:
        raise RuntimeError("Android device or connection changed.")
    if wireless and _run(ADB, "-t", transport, "get-serialno") != adb_name:
        raise RuntimeError("Wireless debugging transport changed.")
    return target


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
    _target: _Device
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
        transport = self._target.transport
        try:
            with TemporaryDirectory() as tmp:
                check = Path(tmp) / "check.apk"
                self._target.verify()
                _pull(transport, check)
                if (_digest(check) != self._installed_hash or _digest(self._backup) != self._installed_hash
                        or _digest(self._apk) != self._candidate_hash):
                    raise RuntimeError("Device, backup or package changed after confirmation.")
                self._target.verify()
                if not recheck():
                    raise RuntimeError("Upgrade authorization expired.")
                result = _run(ADB, "-t", transport, "install", "-r", self._apk, timeout=120)
                if "Success" not in result.splitlines():
                    raise RuntimeError("Android installation could not be confirmed.")
                self._target.verify()
                _pull(transport, Path(tmp) / "updated.apk")
                if _digest(Path(tmp) / "updated.apk") != self._candidate_hash:
                    raise RuntimeError("Installed Android package differs from the approved APK.")
        except OSError:
            raise RuntimeError("Android upgrade file check failed.") from None


def prepare_android(apk: Path, version: str, backup_dir: Path, *, connection="auto") -> PreparedAndroid:
    """Inspect a privately staged build and save the installed APK before prompting."""
    try:
        java = _run("/usr/libexec/java_home", "-v", "17", "-F")
        if not java.startswith("/") or ":" in java or "\n" in java:
            raise RuntimeError("JDK 17 is required.")
        digest = _digest(apk)
        new, code, signer = _inspect(apk, java)
        if new != version:
            raise RuntimeError("Unexpected Android target version.")
        device = _device(connection, discover=True)
        backup = backup_dir / "MacPilot-android.apk"
        backup.touch(mode=0o600, exist_ok=False)
        _pull(device.transport, backup)
        old, old_code, old_signer = _inspect(backup, java)
        if (signer != old_signer or code <= old_code
                or tuple(map(int, new.split("."))) < tuple(map(int, old.split(".")))):
            raise RuntimeError("APK signer mismatch or not a newer Android build.")
        kind = "Wi-Fi" if device.connection == "wifi" else "USB"
        suffix = (_instance(_wifi_name(device.serial)) if device.connection == "wifi" else device.serial)[-4:]
        summary = f"Android {kind} · {device.model} (…{suffix}) · {old} ({old_code}) → {new} ({code})"
        return PreparedAndroid(summary, device, apk, backup, digest, _digest(backup))
    except OSError:
        raise RuntimeError("Could not prepare Android package backup.") from None

"""Local trust for one Lab phone, separate from both signaling and MacPilot."""
import argparse
import hashlib
import hmac
import os
from pathlib import Path
import re
import stat
import tempfile


HOME = Path.home() / "Library" / "Application Support" / "MacPilot P2P Lab"


class Device:
    def __init__(self, path, phone):
        self.path = Path(path)
        self.scope = hashlib.sha256(bytes.fromhex(phone)).hexdigest()

    def load(self):
        try:
            fd = os.open(self.path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        except FileNotFoundError:
            return None
        with os.fdopen(fd, encoding="ascii") as src:
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode) or info.st_mode & 0o077 or info.st_uid != os.getuid():
                raise PermissionError("device record must be private")
            parts = src.read(160).splitlines()
        if (len(parts) != 3 or parts[:2] != ["lab07", self.scope]
                or not re.fullmatch("[a-f0-9]{64}", parts[2])):
            raise ValueError("device record and directory do not match")
        return bytes.fromhex(parts[2])

    def save(self, key):
        if len(key) != 32:
            raise ValueError("invalid device key")
        parent = self.path.parent
        parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        if parent.is_symlink() or parent.stat().st_mode & 0o077:
            raise PermissionError("use a private device directory")
        # Publish a complete file without replacing an existing trusted device.
        with tempfile.NamedTemporaryFile(mode="w", dir=parent, encoding="ascii") as f:
            print("lab07", self.scope, key.hex(), sep="\n", file=f)
            f.flush()
            os.fsync(f.fileno())
            os.link(f.name, self.path)

    def authorized(self, key):
        try:
            return hmac.compare_digest(self.load() or b"", key)
        except (OSError, ValueError):
            return False

    def forget(self):
        if self.load() is not None:
            self.path.unlink()


if __name__ == "__main__":
    from signaling.rendezvous import credentials

    cli = argparse.ArgumentParser()
    cli.add_argument("--credentials", required=True)
    cli.add_argument("--device", type=Path, default=HOME / "paired.device")
    cli.add_argument("--forget", action="store_true", required=True)
    options = cli.parse_args()
    Device(options.device, credentials(options.credentials)[1]).forget()
    print("Local Lab pairing removed")

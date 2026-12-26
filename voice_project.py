"""Mac-selected workspace for an explicitly confirmed Codex development call."""
from dataclasses import dataclass, field
import os
from pathlib import Path
import stat
import secrets
import unicodedata


def display_name(name):
    # Do not send terminal control characters, direction overrides or paths.
    label = "".join(ch for ch in name if ch not in "\\\u2028\u2029"
                    and not unicodedata.category(ch).startswith("C"))[:255]
    return label if label.strip() and label not in (".", "..") else ""


@dataclass(frozen=True)
class Project:
    root: Path
    device: int
    inode: int
    grant: str = field(default_factory=lambda: secrets.token_urlsafe(18), compare=False, repr=False)

    @classmethod
    def select(cls, value):
        """Called only by the local menu app, never from a phone request."""
        if not isinstance(value, str) or not os.path.isabs(value):
            return None
        try:
            root = Path(value).resolve(strict=True)
            if (not root.is_dir() or root == Path.home().resolve() or root.is_mount()
                    or not os.access(root, os.R_OK | os.W_OK | os.X_OK)
                    or not root.name.strip() or display_name(root.name) != root.name):
                return None
            st = root.stat()
            return cls(root, st.st_dev, st.st_ino)
        except (OSError, ValueError, RuntimeError):
            return None

    def valid(self):
        return self == self.select(str(self.root))

    def top_level_files(self):
        # Shell edits can complete without a fileChange notification. Compare
        # only ordinary visible files directly in this directory, never contents.
        try:
            fd = os.open(self.root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                info = os.fstat(fd)
                if (info.st_dev, info.st_ino) != (self.device, self.inode):
                    return None
                files = {}
                with os.scandir(fd) as entries:
                    for index, entry in enumerate(entries):
                        if index >= 512:
                            return None  # do not compare partial snapshots
                        if entry.name.startswith("."):
                            continue
                        info = entry.stat(follow_symlinks=False)
                        if stat.S_ISREG(info.st_mode):
                            files[Path(entry.name)] = (info.st_ino, info.st_size, info.st_mtime_ns)
                return files
            finally:
                os.close(fd)
        except OSError:
            return None

    def options(self):
        return dict(ephemeral=False, cwd=str(self.root), sandbox="workspace-write",
                    approvalPolicy="on-request", runtimeWorkspaceRoots=[str(self.root)],
                    config={"sandbox_workspace_write": {
                        "network_access": False, "writable_roots": [],
                        "exclude_tmpdir_env_var": True, "exclude_slash_tmp": True,
                    }})

    def accepts(self, result):
        policy = result.get("sandbox") or {}
        return (self.valid() and result.get("cwd") == str(self.root)
                and result.get("runtimeWorkspaceRoots") == [str(self.root)]
                and result.get("approvalPolicy") == "on-request"
                and policy.get("type") == "workspaceWrite"
                and policy.get("writableRoots", []) in ([], [str(self.root)])
                and policy.get("networkAccess") is False
                and policy.get("excludeTmpdirEnvVar") is True
                and policy.get("excludeSlashTmp") is True)


class Progress:
    """Relay status and successful patch names, never source, paths or transcripts."""
    def __init__(self, project):
        self.project = project
        self.before = None
        self.root = project.root
        self.current = None
        self.finished = set()
        self.files = set()
        self.last = ""

    def message(self, state):
        return dict(type="task", state=state, files=len(self.files), name=self.last)

    def _changed(self, item):
        if item.get("type") != "fileChange" or item.get("status") != "completed":
            return False
        changed = False
        for patch in item.get("changes", []):
            path = patch.get("path")
            if not isinstance(path, str) or not path:
                continue
            try:
                relative = (self.root / path).resolve().relative_to(self.root)
            except (OSError, ValueError, RuntimeError):
                continue
            if relative.name and relative not in self.files:
                self.files.add(relative)
                self.last = display_name(relative.name)
                changed = True
        return changed

    def event(self, method, params):
        turn = params.get("turn") or {}
        item = params.get("item") or {}
        if method == "turn/started":
            ident = turn.get("id")
        elif (method in ("thread/realtime/item/started", "thread/realtime/item/completed")
              and item.get("type") == "turnInputAccepted"):
            ident = item.get("turn_id")
        elif method == "item/completed":
            if self.current and params.get("turnId") == self.current and self._changed(item):
                return self.message("editing")
            return None
        elif method == "turn/completed":
            if not self.current or turn.get("id") != self.current:
                return None
            for entry in turn.get("items") or []:
                self._changed(entry)
            if self.before is not None:
                after = self.project.top_level_files()
                if after is not None:
                    for path in sorted(self.before.keys() | after.keys()):
                        if self.before.get(path) != after.get(path) and path not in self.files:
                            self.files.add(path)
                            self.last = display_name(path.name)
                self.before = None
            self.finished.add(self.current)
            self.current = None
            status = turn.get("status")
            return self.message(status if status in ("completed", "interrupted") else "failed")
        else:
            return None
        if not ident or ident == self.current or ident in self.finished:
            return None
        self.current = ident
        self.before = self.project.top_level_files()
        self.files.clear()
        self.last = ""
        return self.message("started")

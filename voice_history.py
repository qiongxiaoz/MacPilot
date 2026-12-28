"""Bounded project-call history in MacPilot's private pairing database."""
from collections import deque
import hashlib
import json
from pathlib import Path
import re


LIMIT = 60
MAX_TEXT = 4000
# A smaller window for realtime V3 than the transcript shown on the phone.
INITIAL_MESSAGES = 12
INITIAL_BYTES = 6144
_INTERNAL = re.compile(
    r"^\s*The user just ended their realtime session\. Here is the remaining handoff/transcript tail\.|"
    r"</?\s*(?:realtime_delegation|transcript_delta|tool_call|tool_result|think|thinking|"
    r"analysis|reasoning|system-reminder|developer_instructions)\b|<\|(?:analysis|channel|tool)\|>",
    re.I)


def match_project(data, root):
    """An ambiguous project or a parent directory must not capture the call."""
    ids = set()
    for project in data if isinstance(data, list) else ():
        if not isinstance(project, dict) or not isinstance(project.get("roots"), list):
            continue
        ident = project.get("id")
        if not isinstance(ident, str) or not ident.strip():
            continue
        for entry in project["roots"]:
            path = entry.get("path") if isinstance(entry, dict) else None
            try:
                if isinstance(path, str) and Path(path).is_absolute() and Path(path).resolve() == root:
                    ids.add(ident)
            except (OSError, RuntimeError, ValueError):
                continue
    return ids.pop() if len(ids) == 1 else None


def _final(item, legacy=False):
    if not isinstance(item, dict) or item.get("type") != "agentMessage":
        return None
    if item.get("phase") != "final_answer" and not (legacy and item.get("phase") is None):
        return None
    moderation = item.get("moderation")
    if moderation and (not isinstance(moderation, dict) or moderation.get("moderated")):
        return None
    return item.get("text")


class History:
    def __init__(self, db, project, pub):
        self.db = db
        self.pending = None
        # A reconnect reuses this object. A redial gets a fresh one, even when
        # the voice thread and the stored context are unchanged.
        self.call_messages = deque(maxlen=LIMIT)
        # Keep identifiers out of the added tables. The existing pairing row
        # owns all its projects; a fresh enrollment must never revive old calls.
        scope = hashlib.sha256(pub + json.dumps(
            [str(project.root), project.device, project.inode]).encode()).digest()
        with db:
            db.execute("""CREATE TABLE IF NOT EXISTS voice_projects (
                id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,
                scope BLOB UNIQUE NOT NULL, thread TEXT)""")
            db.execute("""CREATE TABLE IF NOT EXISTS voice_messages (
                id INTEGER PRIMARY KEY, project INTEGER NOT NULL, role TEXT NOT NULL,
                text TEXT NOT NULL, turn BLOB, UNIQUE(project, turn))""")
            db.execute("""CREATE TRIGGER IF NOT EXISTS voice_revoke AFTER DELETE ON devices BEGIN
                DELETE FROM voice_messages WHERE project IN
                    (SELECT id FROM voice_projects WHERE owner=OLD.rowid);
                DELETE FROM voice_projects WHERE owner=OLD.rowid;
                END""")
            db.execute("""INSERT OR IGNORE INTO voice_projects(owner,scope)
                          SELECT rowid,? FROM devices WHERE pub=?""", (scope, pub))
            row = db.execute("""SELECT id FROM voice_projects JOIN devices
                                ON owner=devices.rowid WHERE scope=? AND pub=?""",
                             (scope, pub)).fetchone()
        self.key = row[0] if row else None

    def thread_id(self):
        row = self.db.execute("SELECT thread FROM voice_projects WHERE id=?", (self.key,)).fetchone()
        return row[0] if row else None

    def bind(self, thread_id):
        if not isinstance(thread_id, str) or not thread_id.strip():
            raise ValueError("missing thread")
        self.pending = None
        with self.db:
            self.db.execute("UPDATE voice_projects SET thread=? WHERE id=?", (thread_id, self.key))

    def messages(self):
        rows = self.db.execute("""SELECT role,text FROM voice_messages WHERE project=?
                                  ORDER BY id DESC LIMIT ?""", (self.key, LIMIT)).fetchall()
        return [dict(role=role, text=text) for role, text in reversed(rows)]

    def initial_items(self):
        """Recent public conversation for this phone and project, oldest first."""
        items = []
        remaining = INITIAL_BYTES
        for message in reversed(self.messages()[-INITIAL_MESSAGES:]):
            role, text = message["role"], message["text"]
            if role not in ("user", "assistant") or not isinstance(text, str) or _INTERNAL.search(text):
                continue
            # Leave room for the preceding question even after a long answer.
            part = text.encode()[:INITIAL_BYTES // 2].decode(errors="ignore").strip()
            size = len(part.encode())
            if size > remaining:
                break
            if part:
                items.append(dict(role=role, text=part))
                remaining -= size
        return items[::-1]

    def _save(self, role, text, turn=None):
        if role not in ("user", "assistant") or not isinstance(text, str) or _INTERNAL.search(text):
            return None
        text = text.strip()[:MAX_TEXT].encode("utf-8", "replace").decode()
        thread = self.thread_id()
        if not text or not thread:
            return None
        # The same transcript may arrive as both a sealed frame and a done
        # notification. A final agent item may be replayed at turn completion.
        last = self.db.execute("""SELECT role,text FROM voice_messages WHERE project=?
                                  ORDER BY id DESC LIMIT 1""", (self.key,)).fetchone()
        if self.call_messages and last == (role, text):
            return None
        token = hashlib.sha256(json.dumps([thread, turn]).encode()).digest() if turn else None
        with self.db:
            inserted = self.db.execute("""INSERT OR IGNORE INTO voice_messages(project,role,text,turn)
                SELECT id,?,?,? FROM voice_projects WHERE id=? AND thread=?""",
                (role, text, token, self.key, thread))
            if not inserted.rowcount:
                return None
            self.db.execute("""DELETE FROM voice_messages WHERE project=? AND id NOT IN
                (SELECT id FROM voice_messages WHERE project=? ORDER BY id DESC LIMIT ?)""",
                (self.key, self.key, LIMIT))
        self.call_messages.append((role, text))
        return dict(role=role, text=text)

    def flush(self):
        pending, self.pending = self.pending, None
        if pending and self.thread_id() == pending[0]:
            return self._save(pending[1], pending[2])
        return None

    def event(self, method, params):
        if not isinstance(params, dict):
            return None
        thread = params.get("threadId")
        if not thread or thread != self.thread_id():
            return None
        item = params.get("item")
        if method == "item/completed":
            return self._save("assistant", _final(item), params.get("turnId"))
        if method == "turn/completed":
            turn = params.get("turn")
            if (isinstance(turn, dict) and turn.get("status") == "completed"
                    and isinstance(turn.get("items"), list)):
                for entry in reversed(turn["items"]):
                    text = _final(entry, legacy=True)
                    if text:
                        return self._save("assistant", text, turn.get("id"))
            return None
        if method in ("thread/realtime/closed", "turn/started"):
            return self.flush()
        if method == "thread/realtime/transcript/delta":
            role, part = params.get("role"), params.get("delta")
            if role not in ("user", "assistant") or not isinstance(part, str) or not part:
                return None
            previous = self.flush() if self.pending and self.pending[:2] != (thread, role) else None
            prefix = self.pending[2] if self.pending else ""
            self.pending = (thread, role, (prefix + part)[:MAX_TEXT])
            return previous
        if method == "thread/realtime/transcript/done":
            transcript = params
        elif method == "thread/realtime/item/completed" and isinstance(item, dict):
            if item.get("type") == "transcriptSegment":
                transcript = item
            elif item.get("type") == "frame" and isinstance(item.get("channels"), dict):
                transcript = item["channels"].get("voice_transcript")
            else:
                return None
        else:
            return None
        if not isinstance(transcript, dict):
            return None
        role = transcript.get("role")
        if self.pending and self.pending[:2] == (thread, role):
            self.pending = None
        return self._save(role, transcript.get("text"))

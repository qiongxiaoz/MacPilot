"""Device enrollment, proof of possession and local revocation."""
import asyncio
import base64
import hmac
import hashlib
from pathlib import Path
import re
import secrets
import sqlite3
import time

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.exceptions import InvalidSignature

HOME = Path.home() / "Library" / "Application Support" / "MacPilot"


class Devices:
    def __init__(self, folder):
        if folder is not None:
            folder.mkdir(parents=True,exist_ok=True,mode=0o700)
        self.db=sqlite3.connect(folder/"devices.sqlite3" if folder else ":memory:",timeout=1)
        self.db.execute("CREATE TABLE IF NOT EXISTS devices (pub BLOB PRIMARY KEY)")
        self.db.execute("""CREATE TABLE IF NOT EXISTS screen_login (
            pub BLOB PRIMARY KEY, signer BLOB NOT NULL, approved INTEGER NOT NULL DEFAULT 0)""")
        self.db.commit()

    def known(self,pub):
        return self.db.execute("SELECT 1 FROM devices WHERE pub=?",(pub,)).fetchone() is not None

    def remember(self,pub):
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO devices VALUES (?)",(pub,))

    @staticmethod
    def fingerprint(pub):
        return hashlib.sha256(pub).hexdigest()[:16]

    def public_keys(self):
        return [pub for pub, in self.db.execute("SELECT pub FROM devices")]

    def list_ids(self):
        return [self.fingerprint(row[0]) for row in self.db.execute("SELECT pub FROM devices ORDER BY rowid")]

    def offer_login_key(self, pub, signer):
        if not self.known(pub) or signer == pub or len(signer) != 65 or signer[0] != 4:
            return False
        try:
            ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), signer)
        except ValueError:
            return False
        with self.db:
            changed = self.db.execute("""INSERT INTO screen_login(pub,signer) VALUES (?,?)
                ON CONFLICT(pub) DO UPDATE SET signer=excluded.signer,approved=0
                WHERE signer != excluded.signer""", (pub, signer))
            return changed.rowcount == 1

    def login_key(self, pub, *, approved=True):
        row = self.db.execute("""SELECT signer, approved FROM screen_login
            JOIN devices USING(pub) WHERE pub=?""", (pub,)).fetchone()
        return row[0] if row and (row[1] or not approved) else None

    def set_login(self, pub, digest):
        signer = self.login_key(pub, approved=False)
        if not signer or (digest is not None and hashlib.sha256(signer).hexdigest() != digest):
            return False
        with self.db:
            self.db.execute("UPDATE screen_login SET approved=? WHERE pub=? AND signer=?",
                            (int(digest is not None), pub, signer))
        return True

    def revoke(self, fingerprint):
        with self.db:
            for (pub,) in self.db.execute("SELECT pub FROM devices").fetchall():
                if hmac.compare_digest(self.fingerprint(pub), fingerprint):
                    self.db.execute("DELETE FROM screen_login WHERE pub=?", (pub,))
                    self.db.execute("DELETE FROM devices WHERE pub=?", (pub,))
                    return True
        return False

    def revoke_all(self):
        with self.db:
            self.db.execute("DELETE FROM screen_login")
            self.db.execute("DELETE FROM devices")


class Auth:
    def __init__(self,devices):
        self.devices=devices
        self.renew()

    def renew(self):
        self.token=secrets.token_urlsafe(24)
        self.expires=time.monotonic()+300

    def allowed(self,hello,pub):
        if hello.get("type")=="resume":
            return self.devices.known(pub)
        token=hello.get("token")
        return (hello.get("type")=="enroll" and isinstance(token,str) and bool(self.token)
                and time.monotonic()<self.expires and
                hmac.compare_digest(token.encode(),self.token.encode()))

    async def verify(self,ws, *, resume_only=None):
        try:
            hello=await ws.receive_json(timeout=6)
            if not isinstance(hello,dict):
                return None
            pub=base64.b64decode(hello["publicKey"],validate=True)
            if resume_only is not None and (hello.get("type") != "resume" or pub != resume_only):
                return None
            if len(pub)!=65 or pub[0]!=4 or not self.allowed(hello,pub):
                return None
            key=ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(),pub)
            nonce=secrets.token_hex(32)
            await ws.send_json(dict(type="challenge",nonce=nonce))
            reply=await ws.receive_json(timeout=6)
            if not isinstance(reply,dict) or reply.get("type")!="proof":
                return None
            signature=base64.b64decode(reply["signature"],validate=True)
            key.verify(signature,("DiveRelay/v1|"+nonce).encode(),ec.ECDSA(hashes.SHA256()))
            if self.allowed(hello,pub):
                if resume_only is None and hello["type"] == "resume" and "loginKey" in hello:
                    candidate = hello["loginKey"]
                    if isinstance(candidate, str) and len(candidate) == 88:
                        ws.login_key = base64.b64decode(candidate, validate=True)
                # Voice continuity is scoped to this verified socket, never the pairing record.
                if "voiceResume" in hello:
                    ref = hello["voiceResume"]
                    if hello["type"] != "resume" or not isinstance(ref, str) or not re.fullmatch(r"new|[a-f0-9]{64}",ref):
                        return None
                    ws.voice_resume = ref
                    ws.voice_ack = hello.get("voiceAck") is True
                return pub,hello["type"]
        except (KeyError, ValueError, TypeError, TimeoutError, InvalidSignature,
                RecursionError, ConnectionError, asyncio.IncompleteReadError):
            pass
        return None

    def commit(self,pub,method):
        if method=="enroll":
            self.devices.remember(pub)
        # A resumed viewer also dismisses the enrollment sheet. Retire its code.
        self.token=""

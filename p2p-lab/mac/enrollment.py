"""One fresh, authenticated presence challenge per negotiation."""
import secrets

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.ciphers.aead import AESGCM


def seal(key, rid, stage, data):
    nonce = secrets.token_bytes(12)
    aad = f"lab07:{stage}:{rid}".encode("ascii")
    return (nonce + AESGCM(key).encrypt(nonce, data, aad)).hex()


def unseal(key, rid, stage, box):
    raw = bytes.fromhex(box)
    aad = f"lab07:{stage}:{rid}".encode("ascii")
    return AESGCM(key).decrypt(raw[:12], raw[12:], aad)


class Challenge:
    def __init__(self, key, *, enrolling):
        self.id = secrets.token_hex(20)
        self._key = key
        self._private = ec.generate_private_key(ec.SECP256R1()) if enrolling else None
        message = b"ready"
        if self._private:
            public = self._private.public_key().public_bytes(
                serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            message = b"pair|" + public.hex().encode("ascii")
        self.presence = seal(key, self.id, "presence", message)

    def accept(self, box):
        try:
            data = unseal(self._key, self.id, "join", box).decode("ascii")
        except InvalidTag:
            raise ValueError("untrusted phone") from None
        network, sep, remote = data.partition("|")
        if network not in ("cellular", "wifi") or bool(self._private) != bool(sep):
            raise ValueError("unexpected join")
        if self._private is None:
            return network, self._key
        if len(remote) != 182:
            raise ValueError("invalid enrollment key")
        public = serialization.load_der_public_key(bytes.fromhex(remote))
        if not isinstance(public, ec.EllipticCurvePublicKey) or not isinstance(public.curve, ec.SECP256R1):
            raise ValueError("invalid phone key")
        shared = self._private.exchange(ec.ECDH(), public)
        key = HKDF(algorithm=hashes.SHA256(), length=32, salt=self._key,
                   info=("lab07:pair:" + self.id).encode("ascii")).derive(shared)
        return network, key

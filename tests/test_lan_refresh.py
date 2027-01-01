"""Use disposable LAN identities only. No current device or network required."""
import base64
from pathlib import Path
from tempfile import TemporaryDirectory
import time
import unittest

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

from lan import server_identity
from lan_refresh import payload


class LanRefreshTests(unittest.TestCase):
    def setUp(self):
        temp=TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder=Path(temp.name)
        _, self.pin=server_identity("192.168.10.7",self.folder)

    def test_old_identity_authorizes_only_new_endpoint(self):
        before=int(time.time())
        raw=payload(self.pin,"10.1.2.3",9387,self.folder)
        prefix, origin, pin, issued, nonce, der, sig=raw.split("|")
        self.assertEqual(prefix,"macpilot-lan-v1")
        self.assertEqual(origin,"https://10.1.2.3:9387")
        self.assertEqual(pin,server_identity("10.1.2.3",self.folder)[1])
        self.assertLessEqual(before,int(issued))
        self.assertLessEqual(int(issued),int(time.time()))
        self.assertNotEqual(nonce,payload(self.pin,"10.1.2.3",9387,self.folder).split("|")[4])
        cert=x509.load_der_x509_certificate(base64.b64decode(der))
        self.assertEqual(cert.fingerprint(hashes.SHA256()).hex(),self.pin)
        def verify(content):
            cert.public_key().verify(base64.b64decode(sig),content.encode("ascii"),ec.ECDSA(hashes.SHA256()))
        proof=raw.rsplit("|",1)[0]
        verify(proof)
        for value in (origin,pin,issued,nonce):
            with self.assertRaises(InvalidSignature):
                verify(proof.replace(value,"changed"))
        self.assertLess(len(raw),2048)

    def test_never_provision_for_an_unknown_or_unsafe_destination(self):
        for pin,address,port in [(self.pin,"192.168.10.7",1234),("a"*64,"10.0.1.2",1234),
                                 (self.pin,"203.0.113.1",1234),(self.pin,"10.0.1.2",80),
                                 (self.pin,"10.0.1.2",65536),(self.pin,"100.64.0.1",1234)]:
            with self.assertRaises(ValueError):
                payload(pin,address,port,self.folder)
        self.assertEqual(len(list(self.folder.iterdir())),1)

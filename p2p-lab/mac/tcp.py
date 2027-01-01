"""One-shot pinned TLS fallback on a specific local interface address."""
import asyncio
import datetime as dt
import hmac
import ipaddress
import secrets
import ssl
import tempfile
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec

from signaling.batch import category
from signaling.protocol import eligible


def public_host(interface_addresses):
    """Only consider assigned host addresses, never the STUN UDP mapping."""
    for family in ('v6', 'v4'):
        for host in sorted(interface_addresses):
            if category(host) == family and eligible(host):
                if family == 'v4' or ipaddress.ip_address(host) in ipaddress.ip_network('2000::/3'):
                    return host
    return None


def identity():
    key = ec.generate_private_key(ec.SECP256R1())
    now = dt.datetime.now(dt.timezone.utc)
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, 'lab.invalid')])
    cert = (x509.CertificateBuilder().issuer_name(name).subject_name(name)
            .serial_number(x509.random_serial_number()).public_key(key.public_key())
            .not_valid_before(now - dt.timedelta(minutes=2))
            .not_valid_after(now + dt.timedelta(minutes=10))
            .add_extension(x509.SubjectAlternativeName([x509.DNSName('lab.invalid')]), False)
            .sign(key, hashes.SHA256()).public_bytes(ser.Encoding.PEM))
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    with tempfile.TemporaryDirectory() as directory:
        file = Path(directory) / 'session.pem'
        file.write_bytes(cert + key.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8,
                                                  ser.NoEncryption()))
        ctx.load_cert_chain(file)
    return ctx, cert.decode()


class Channel:
    def __init__(self, writer, prefix):
        self.writer = writer
        self.prefix = prefix

    @property
    def bufferedAmount(self):
        return self.writer.transport.get_write_buffer_size()

    def send(self, value):
        if self.writer.is_closing():
            raise ConnectionError('TCP closed')
        if isinstance(value, bytes):
            if len(value) == 1000 and self.prefix == b'P':
                self.writer.write(b'B' + value)
            elif 0 < len(value) <= 12288:
                self.writer.write(b'M' + len(value).to_bytes(2, 'big') + value)
            else:
                raise ValueError('invalid media frame')
        else:
            self.writer.write(self.prefix + value.encode() + b'\n')


class TlsPeer:
    """Same one-time identity, framing and authentication for both TCP roles."""
    def __init__(self, public, family):
        self.public = public
        self.family = family
        self.ctx, cert = identity()
        self.settings = dict(cert=cert, token=secrets.token_hex(32), public=public)
        self.ready = asyncio.Event()
        self.server = None
        self.clients = set()
        self.messages = asyncio.Queue(32)
        self.data = asyncio.Queue(2048)

    async def accept(self, reader, writer):
        task = asyncio.current_task()
        self.clients.add(task)
        try:
            first = await asyncio.wait_for(reader.readline(), 2)
            if self.ready.is_set() or not hmac.compare_digest(first, (self.settings['token']+'\n').encode()):
                return
            self.control = Channel(writer, b'C')
            self.probe = Channel(writer, b'P')
            self.ready.set()
            if self.server:
                self.server.close()
            while True:
                kind = await reader.readexactly(1)
                if kind == b'B':
                    await self.data.put(await reader.readexactly(1000))
                elif kind == b'M':
                    size = int.from_bytes(await reader.readexactly(2), 'big')
                    if getattr(self, "formal", False):
                        if not 9 < size <= 12288:
                            break
                        await self.messages.put(await reader.readexactly(size))
                    elif size == 657:
                        await self.data.put(await reader.readexactly(size))
                    else:
                        break
                elif kind in (b'P', b'C'):
                    line = await reader.readuntil()
                    queue = self.data if kind == b'P' else self.messages
                    await queue.put(line[:-1].decode('ascii'))
                else:
                    break
        except (OSError, EOFError, ValueError, asyncio.LimitOverrunError):
            pass
        finally:
            writer.close()
            self.clients.discard(task)

    async def open(self):
        await self.ready.wait()
        return self

    def selected(self):
        if self.control.writer.is_closing():
            raise ConnectionError('TCP closed')
        return dict(protocol='tcp', family=self.family, public=self.public)

    async def close_clients(self):
        tasks = list(self.clients)
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


class Listener(TlsPeer):
    def __init__(self, host, *, public=False):
        address = ipaddress.ip_address(host)
        if public:
            if not public_host({host}):
                raise ValueError('global unicast address required')
        elif category(host) != 'lan' and not address.is_loopback:
            raise ValueError('LAN only')
        super().__init__(public, address.version)
        self.host = host

    async def __aenter__(self):
        self.server = await asyncio.start_server(self.accept, self.host, 0, ssl=self.ctx,
                                                 ssl_handshake_timeout=3, ssl_shutdown_timeout=1,
                                                 limit=4096, backlog=3)
        self.expiry = asyncio.get_running_loop().call_later(30, self.server.close)
        self.settings.update(host=self.host, port=self.server.sockets[0].getsockname()[1])
        return self

    async def __aexit__(self, *_):
        self.expiry.cancel()
        self.server.close()
        await self.close_clients()
        await self.server.wait_closed()

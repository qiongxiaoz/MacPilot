"""IPv4 TCP simultaneous open. A STUN server only sees a Binding request."""
import asyncio
import socket
import struct
import sys

from aioice import stun

from mac.tcp import TlsPeer
from signaling.batch import category

STUN = ('stunserver2025.stunprotocol.org', 3478)


class TcpMapping:
    def __init__(self, host, interface):
        self.host = host
        self.interface = interface
        self.writer = None

    def _bound(self, port):
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            sock.setblocking(False)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            if sys.platform == 'darwin':
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
            if self.interface:
                index = socket.if_nametoindex(self.interface)
                sock.setsockopt(socket.IPPROTO_IP, 25, index)  # Darwin IP_BOUND_IF
                if sock.getsockopt(socket.IPPROTO_IP, 25) != index:
                    raise ConnectionError('wrong interface')
            sock.bind((self.host, port))
            return sock
        except BaseException:
            sock.close()
            raise

    async def __aenter__(self):
        self.sock = self._bound(0)
        self.port = self.sock.getsockname()[1]
        return self

    async def discover(self, server=STUN):
        loop = asyncio.get_running_loop()
        async with asyncio.timeout(5):
            addr = (await loop.getaddrinfo(*server, family=socket.AF_INET,
                                           type=socket.SOCK_STREAM))[0][4]
            if server == STUN and category(addr[0]) != 'v4':
                raise ValueError('nonpublic TCP STUN')
            await loop.sock_connect(self.sock, addr)
            reader, self.writer = await asyncio.open_connection(sock=self.sock, limit=2048)
            request = stun.Message(stun.Method.BINDING, stun.Class.REQUEST)
            self.writer.write(bytes(request))
            await self.writer.drain()
            try:
                header = await reader.readexactly(20)
                size = int.from_bytes(header[2:4], 'big')
                if size > 2048 or size % 4 or header[4:] != bytes(request)[4:]:
                    raise ValueError('invalid binding header')
                reply = stun.parse_message(header + await reader.readexactly(size))
            except (EOFError, struct.error, IndexError) as exc:
                raise ValueError('invalid TCP binding') from exc
            endpoint = reply.attributes.get('XOR-MAPPED-ADDRESS')
            if (reply.message_class != stun.Class.RESPONSE or reply.message_method != stun.Method.BINDING
                    or not endpoint or category(endpoint[0]) != 'v4' or endpoint[1] < 1024):
                raise ValueError('no usable TCP mapping')
            return endpoint

    def peer_socket(self):
        return self._bound(self.port)

    async def __aexit__(self, *_):
        if self.writer:
            self.writer.close()
        else:
            self.sock.close()


class Simultaneous(TlsPeer):
    def __init__(self, mapping, endpoint):
        super().__init__(True, 4)
        self.settings.update(host=endpoint[0], port=endpoint[1])
        self.mapping = mapping
        self.transport = None
        self.phase = 'bind'

    async def __aenter__(self):
        self.sock = self.mapping.peer_socket()
        return self

    async def connect(self, endpoint):
        loop = asyncio.get_running_loop()
        self.phase = 'connect'
        async with asyncio.timeout(6):
            await loop.sock_connect(self.sock, endpoint)
        # Both ends actively open TCP. Only the Mac acts as the TLS server.
        self.phase = 'tls'
        reader = asyncio.StreamReader(limit=4096)
        self.transport, _ = await loop.connect_accepted_socket(
            lambda: asyncio.StreamReaderProtocol(reader, self.accept), self.sock,
            ssl=self.ctx, ssl_handshake_timeout=2.5, ssl_shutdown_timeout=1)
        self.phase = 'auth'
        await asyncio.wait_for(self.open(), 2.2)
        self.phase = 'echo'

    async def __aexit__(self, *_):
        if self.transport:
            self.transport.close()
        else:
            self.sock.close()
        await self.close_clients()

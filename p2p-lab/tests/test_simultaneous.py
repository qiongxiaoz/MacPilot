import asyncio
import unittest

from aioice import stun


class SimultaneousOpen(unittest.IsolatedAsyncioTestCase):
    async def test_stun_framing_keeps_same_local_port_for_peer(self):
        from mac.simultaneous import TcpMapping
        seen = []

        async def binding(reader, writer):
            seen.append(writer.get_extra_info('peername'))
            request = stun.parse_message(await reader.readexactly(20))
            reply = stun.Message(stun.Method.BINDING, stun.Class.RESPONSE, request.transaction_id)
            reply.attributes['XOR-MAPPED-ADDRESS'] = ('1.1.1.1', 41000)
            frame = bytes(reply)
            writer.write(frame[:7])
            await writer.drain()
            await asyncio.sleep(.01)
            writer.write(frame[7:])
            await reader.read()
            writer.close()

        async with await asyncio.start_server(binding, '127.0.0.1', 0) as server:
            async with TcpMapping('127.0.0.1', None) as mapping:
                self.assertEqual(await mapping.discover(server.sockets[0].getsockname()),
                                 ('1.1.1.1', 41000))
                with mapping.peer_socket() as outgoing:
                    self.assertEqual(outgoing.getsockname(), seen[0])

    def test_only_offered_signed_public_tcp_mapping_can_join_the_race(self):
        import json
        import secrets
        from signaling.batch import parse
        from signaling.service import proof
        from mac.routes import TCP_ROUTES
        key = secrets.token_bytes(32)

        def answer(endpoint):
            payload = json.dumps(dict(answers={}, nat='changed', network='cellular', so=endpoint))
            return json.dumps(dict(payload=payload, proof=proof(key, 'reply:'+payload)))

        valid = dict(host='1.1.1.1', port=42000)
        with self.assertRaises(ValueError):
            parse(key, answer(valid), {})
        for bad in [dict(valid, port=443), dict(valid, port=True), dict(valid, host='10.0.0.1'),
                    dict(valid, host='::1'), dict(valid, relay=True), "arbitrary", None]:
            with self.assertRaises(ValueError):
                parse(key, answer(bad), {}, allow_so=True)
        self.assertEqual(parse(key, answer(valid), {}, allow_so=True)['so'], valid)
        self.assertIn('tcp-so', TCP_ROUTES)


    async def test_active_open_uses_bound_port_and_authenticates_phone_over_tls(self):
        import socket
        import ssl
        from mac.simultaneous import TcpMapping, Simultaneous
        loop = asyncio.get_running_loop()
        with socket.socket() as remote:
            remote.setblocking(False)
            remote.bind(('127.0.0.1', 0))
            remote.listen(1)
            async with TcpMapping('127.0.0.1', None) as mapping:
                async with Simultaneous(mapping, ('1.1.1.1', 41000)) as peer:
                    async def phone():
                        sock, source = await loop.sock_accept(remote)
                        self.assertEqual(source[1], mapping.port)
                        trust = ssl.create_default_context(cadata=peer.settings['cert'])
                        reader, writer = await asyncio.open_connection(
                            sock=sock, ssl=trust, server_hostname='lab.invalid')
                        try:
                            writer.write((peer.settings['token'] + '\nCcellular\n').encode())
                            self.assertEqual(await reader.readline(), b'Pq1\n')
                        finally:
                            writer.close()

                    async def mac():
                        await peer.connect(remote.getsockname())
                        self.assertEqual(await peer.messages.get(), 'cellular')
                        peer.probe.send('q1')

                    async with asyncio.timeout(4):
                        await asyncio.gather(phone(), mac())


    async def test_udp_loss_selects_tcp_so_and_reduces_load_without_relay(self):
        from mac.routes import Quality, race
        used = []
        async def probe(name):
            return Quality(145 if name == 'tcp-so' else 22, 0, 0)
        async def deliver(name, quality):
            used.append(name)
            if name == 'v4':
                raise ConnectionError()
            return quality.rate(8)
        self.assertEqual(await race(['tcp-so','v4'], probe, deliver), 4)
        self.assertEqual(used, ['v4','tcp-so'])
        with self.assertRaises(ConnectionError):
            await race(['tcp-so','v4'], lambda _: asyncio.sleep(0), deliver)
        with self.assertRaises(ValueError):
            await race(['tcp-so','relay'], probe, deliver)

    async def test_unrelated_binding_reply_cannot_supply_a_tcp_candidate(self):
        from mac.simultaneous import TcpMapping

        async def unrelated(reader, writer):
            request = await reader.readexactly(20)
            wrong = bytes([request[8] ^ 1]) + request[9:]
            response = stun.Message(stun.Method.BINDING, stun.Class.RESPONSE, wrong)
            response.attributes['XOR-MAPPED-ADDRESS'] = ('1.1.1.1', 41000)
            writer.write(bytes(response))
            await writer.drain()
            writer.close()

        async with await asyncio.start_server(unrelated, '127.0.0.1', 0) as server:
            async with TcpMapping('127.0.0.1', None) as mapping:
                with self.assertRaises(ValueError):
                    await mapping.discover(server.sockets[0].getsockname())

    async def test_two_active_loopback_sockets_can_exchange_data_without_listening(self):
        import threading
        from mac.simultaneous import TcpMapping

        def exchange(sock, dest, barrier):
            sock.settimeout(1)
            barrier.wait(timeout=2)
            try:
                sock.connect(dest)
                sock.sendall(b'P')
                return sock.recv(1) == b'P'
            except OSError:
                return False

        # A loopback SYN can be rejected before the other thread even runs.
        # Never start a listener to make the platform capability check pass.
        for _ in range(5):
            async with TcpMapping('127.0.0.1', None) as a, TcpMapping('127.0.0.1', None) as b:
                with a.peer_socket() as left, b.peer_socket() as right:
                    barrier = threading.Barrier(2)
                    result = await asyncio.gather(
                        asyncio.to_thread(exchange, left, right.getsockname(), barrier),
                        asyncio.to_thread(exchange, right, left.getsockname(), barrier))
                    if all(result):
                        return
        self.skipTest("loopback simultaneous open unavailable or SYNs did not overlap")

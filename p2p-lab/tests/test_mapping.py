import asyncio
import unittest

from aioice import stun
from mac.direct import Peer
from mac.mapping import classify


class Mapping(unittest.IsolatedAsyncioTestCase):
    def test_mapping_compares_distinct_destinations_only(self):
        a, b = ('192.0.2.1', 3478), ('192.0.2.2', 3478)
        first, other = ('203.0.113.2', 5500), ('203.0.113.2', 5510)
        self.assertEqual(classify([(a, first), (a, first)]), 'insufficient')
        self.assertEqual(classify([(a, first), (b, first)]), 'same')
        self.assertEqual(classify([(a, first), (b, other)]), 'changed')
        self.assertEqual(classify([]), 'no-response')

    async def test_two_stun_responses_use_same_source_and_overlap(self):
        loop = asyncio.get_running_loop()
        seen = {}

        class Responder(asyncio.DatagramProtocol):
            def connection_made(self, transport):
                self.transport = transport

            def datagram_received(self, data, sender):
                req = stun.parse_message(data)
                seen[self.transport] = (sender, req.transaction_id)
                if len(seen) == 2:
                    for sock, (target, token) in seen.items():
                        response = stun.Message(stun.Method.BINDING, stun.Class.RESPONSE, token)
                        response.attributes['XOR-MAPPED-ADDRESS'] = ('203.0.113.7', 5000)
                        sock.sendto(bytes(response), target)

        from mac.direct import physical_addresses
        addr = next(a for a in physical_addresses() if ":" not in a)
        servers = []
        for _ in range(2):
            transport, _ = await loop.create_datagram_endpoint(Responder, local_addr=(addr, 0))
            self.addCleanup(transport.close)
            servers.append('stun:%s:%s' % transport.get_extra_info('sockname')[:2])
        peer = Peer(servers)
        self.addAsyncCleanup(peer.close)
        offer = await peer.offer()
        self.assertEqual(len(seen), 2)
        self.assertEqual(len({src for src, _ in seen.values()}), 1)
        self.assertEqual(peer.mapping, ['same'])
        self.assertEqual(offer.count('typ srflx'), 1)

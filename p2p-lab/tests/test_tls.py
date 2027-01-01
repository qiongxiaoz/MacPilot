import asyncio
import ssl
import unittest

from mac.tcp import Listener


class Fallback(unittest.IsolatedAsyncioTestCase):
    async def test_udp_failure_transfers_to_authenticated_tls_with_real_echoes(self):
        from mac.routes import Quality, race, sample
        async with Listener("127.0.0.1") as server:
            cfg = server.settings
            trust = ssl.create_default_context(cadata=cfg["cert"])
            reader, writer = await asyncio.open_connection(
                cfg["host"], cfg["port"], ssl=trust, server_hostname="lab.invalid")
            try:
                writer.write((cfg["token"] + "\nCcellular\n").encode())
                async def phone():
                    for _ in range(5):
                        line = await reader.readline()
                        self.assertTrue(line.startswith(b'Pq'))
                        writer.write(line)
                    self.assertEqual(await reader.readline(), b'Cstart 4\n')
                    writer.write(b'Creceived\n')

                async def probe(route):
                    if route == 'v4':
                        return Quality(1, 0, 0)
                    await server.open()
                    self.assertEqual(await server.messages.get(), 'cellular')
                    return await sample(server)

                attempts = []
                async def deliver(route, quality):
                    attempts.append(route)
                    if route == 'v4':
                        raise ConnectionError()
                    self.assertEqual(server.selected()['protocol'], 'tcp')
                    server.control.send('start 4')
                    return await server.messages.get()

                async with asyncio.timeout(3):
                    receipt, _ = await asyncio.gather(
                        race(['v4','public-tcp'], probe, deliver, grace=1), phone())
                self.assertEqual(attempts, ['v4','public-tcp'])
                self.assertEqual(receipt, 'received')
            finally:
                writer.close()
                await writer.wait_closed()

    def test_public_listener_is_opt_in_and_requires_a_global_interface_address(self):
        from mac.tcp import public_host
        local = {"10.0.0.1", "100.64.1.2", "127.0.0.1", "fe80::1", "2001:db8::2",
                 "fd7a:115c:a1e0::1", "0.0.0.0", "::", "::ffff:8.8.8.8", "224.0.0.1"}
        self.assertIsNone(public_host(local))
        for host in local:
            with self.assertRaises(ValueError):
                Listener(host, public=True)
        for host in ("2606:4700:4700::1111", "1.1.1.1"):
            with self.assertRaises(ValueError):
                Listener(host)
            self.assertEqual(public_host(local | {host}), host)
            self.assertTrue(Listener(host, public=True).public)

    async def test_only_the_paired_client_can_use_the_ephemeral_tls_socket(self):
        async with Listener("127.0.0.1") as server:
            settings = server.settings
            trust = ssl.create_default_context(cadata=settings["cert"])
            async def dial(token):
                reader, writer = await asyncio.open_connection(
                    settings["host"], settings["port"], ssl=trust, server_hostname="lab.invalid")
                writer.write((token + "\n").encode())
                return reader, writer

            bad, other = await dial("wrong")
            self.assertEqual(await asyncio.wait_for(bad.read(), 2), b"")
            other.close()
            client, writer = await dial(settings["token"])
            try:
                peer = await asyncio.wait_for(server.open(), 2)
                writer.write(b"Cwifi\n")
                self.assertEqual(await asyncio.wait_for(peer.messages.get(), 2), "wifi")
                peer.probe.send("q3")
                self.assertEqual(await client.readline(), b"Pq3\n")
            finally:
                writer.close()

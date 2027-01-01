import asyncio
import unittest

from mac.routes import race, Quality


class Routes(unittest.IsolatedAsyncioTestCase):
    async def test_cellular_tcp_can_finish_while_udp_stalls_or_fail_closed(self):
        async def probe(route):
            if route != 'public-tcp':
                await asyncio.Future()
            return Quality(32, 4, 0)

        async def deliver(route, quality):
            return route

        paths = ['v6', 'v4', 'public-tcp']
        self.assertEqual(await asyncio.wait_for(
            race(paths, probe, deliver, timeout=2, grace=.02), .5), 'public-tcp')
        with self.assertRaisesRegex(ConnectionError, "no working direct path"):
            await race(paths, lambda _: asyncio.sleep(0), deliver)
        with self.assertRaises(ValueError):
            await race(paths + ['relay'], probe, deliver)

    async def test_cellular_udp_fails_then_uses_measured_public_tcp_rate(self):
        tried = []
        async def probe(route):
            return Quality(25, 0, 0) if route == 'v4' else Quality(175, 12, 0)

        async def deliver(route, quality):
            tried.append(route)
            if route == 'v4':
                raise ConnectionError("lost UDP")
            return quality.rate(8)

        paths = ['v4', 'public-tcp']
        self.assertEqual(await race(paths, probe, deliver), 4)
        self.assertEqual(tried, paths)

    async def test_parallel_and_fallback_when_preferred_path_stalls(self):
        started = set()
        gate = asyncio.Event()
        async def probe(route):
            started.add(route)
            if len(started) == 3:
                gate.set()
            await gate.wait()
            if route == 'lan':
                await asyncio.Future()
            return Quality(260 if route == 'v6' else 26, 0, 0)

        async def connect(route, quality):
            return route

        chosen = await asyncio.wait_for(race(['lan','v6','v4'], probe, connect,
                                             timeout=.6, grace=.03), .4)
        self.assertEqual(chosen, 'v4')

    async def test_preferred_failed_after_open_uses_standby_and_reduces_load(self):
        used = []
        async def probe(route):
            return Quality(145 if route=='lan' else 140, 40, .25)
        async def deliver(route, q):
            used.append(route)
            if route=='lan':
                raise ConnectionError()
            return q.rate(8)
        self.assertEqual(await race(['tcp','lan'], probe, deliver), 2)
        self.assertEqual(used, ['lan','tcp'])
        with self.assertRaises(ValueError):
            await race(['relay'], probe, deliver)

    async def test_only_matching_paths_and_no_fallback_to_relay(self):
        from signaling.batch import parse, pack
        import secrets
        from signaling.protocol import description
        key = secrets.token_bytes(32)
        lan = description("answer", "test", "a"*24, ":".join(["AA"]*32),
                          ["1 1 udp 22 192.168.1.25 5050 typ host"])
        result = parse(key,pack(key, {"lan":lan}, "insufficient", "wifi"), {'lan'})
        self.assertEqual(result["answers"], {"lan":lan})
        for bad in [{"lan":lan.replace("host","relay")},{"v6":lan},{"relay":lan}]:
            with self.assertRaises(ValueError):
                parse(key,pack(key,bad,"same","wifi"), {'lan','v6'})

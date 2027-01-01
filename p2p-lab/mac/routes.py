"""Race bounded probes, then send load on only one verified direct path."""
import asyncio
import statistics
import time
from dataclasses import dataclass


TCP_ROUTES = ('tcp', 'public-tcp', 'tcp-so')
ORDER = ('lan', 'v6', 'v4', *TCP_ROUTES)


@dataclass(frozen=True)
class Quality:
    median: float
    variation: float
    loss: float  # fraction of missing echoes

    def rate(self, target):
        if self.loss >= .20 or self.median > 300 or self.variation > 100:
            return max(1, target // 4)
        if self.loss > 0 or self.median > 120 or self.variation > 40:
            return max(1, target // 2)
        return target

    @property
    def score(self):
        return self.median + self.variation + 250 * self.loss


async def race(routes, probe, connect, *, timeout=12, grace=.35):
    if not set(routes).issubset(ORDER):
        raise ValueError("direct paths only")

    async def check(route):
        try:
            async with asyncio.timeout(timeout):
                return await probe(route)
        except (OSError, ValueError):
            return None

    pending = {asyncio.create_task(check(route)): route for route in routes}
    ready = {}
    try:
        while pending or ready:
            if not ready:
                done, _ = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    route = pending.pop(task)
                    if task.result():
                        ready[route] = task.result()
                if not ready:
                    continue
                if pending:
                    await asyncio.wait(pending, timeout=grace)
            for task in list(pending):
                if task.done():
                    route = pending.pop(task)
                    if task.result():
                        ready[route] = task.result()
            best = min(q.score for q in ready.values())
            route = next(k for k in ORDER if k in ready and ready[k].score <= best + 15)
            quality = ready.pop(route)
            try:
                return await connect(route, quality)
            except OSError:
                continue
        raise ConnectionError("no working direct path")
    finally:
        for task in pending:
            task.cancel()
        await asyncio.gather(*pending, return_exceptions=True)

async def sample(peer):
    pending, samples = {}, []
    async def receive():
        while len(samples) < 5:
            msg = await peer.data.get()
            if msg in pending:
                samples.append((time.monotonic() - pending.pop(msg)) * 1000)
    reader = asyncio.create_task(receive())
    try:
        for i in range(5):
            token = 'q' + str(i)
            pending[token] = time.monotonic()
            peer.probe.send(token)
            await asyncio.sleep(.04)
        await asyncio.wait_for(reader, .8)
    except TimeoutError:
        pass
    finally:
        reader.cancel()
        await asyncio.gather(reader, return_exceptions=True)
    if not samples:
        raise ConnectionError("no path echoes")
    changes = [abs(b-a) for a, b in zip(samples, samples[1:])]
    return Quality(statistics.median(samples), statistics.mean(changes) if changes else 0,
                   len(pending)/5)

"""Synthetic 1000-byte messages. Report peer receipts, never socket queue depth."""
import asyncio
import math
import statistics
import time


def number(message, keyword):
    name, value = message.split()
    if name != keyword or not value.isdecimal():
        raise ValueError('invalid measurement')
    return int(value)


def loss(received, sent):
    if not sent or received > sent:
        raise ValueError('invalid packet count')
    return round(100 * (sent - received) / sent, 2)


async def measure(peer, seconds=4, mbps=4):
    if not (1 <= seconds <= 15 and 1 <= mbps <= 16):
        raise ValueError('load out of range')
    start = time.monotonic()
    next_echo = start
    last, target, rate = start, 0., mbps
    checkpoint = start + .75
    sent = probes = 0
    outstanding = {}
    rtts = []
    payload = bytes(1000)

    def collect():
        while not peer.data.empty():
            echo = peer.data.get_nowait()
            if echo in outstanding:
                rtts.append((time.monotonic() - outstanding.pop(echo)) * 1000)

    while (now := time.monotonic()) - start < seconds:
        collect()
        if now >= next_echo:
            peer.selected()
            token = f'p{probes}'
            peer.probe.send(token)
            outstanding[token] = now
            probes += 1
            next_echo = now + .1
        target += (now - last) * rate * 125
        last = now
        if now >= checkpoint:
            stale = sum(now - t > .45 for t in outstanding.values())
            slow = len(rtts) >= 3 and statistics.median(rtts[-3:]) > 200
            if rate > 1 and (slow or stale >= 2 or peer.probe.bufferedAmount > 64000):
                rate = max(1, rate // 2)
                target = sent
            outstanding = {k: t for k, t in outstanding.items() if now - t < 1.5}
            checkpoint = now + .75
        for _ in range(min(16, int(target) - sent)):
            if peer.probe.bufferedAmount > 64000:
                break
            peer.probe.send(payload)
            sent += 1
        await asyncio.sleep(.004)

    duration = time.monotonic() - start
    for _ in range(35):
        await asyncio.sleep(.01)
        collect()
    peer.control.send("end")
    down = number(await asyncio.wait_for(peer.messages.get(), 5), 'count')
    collect()
    peer.control.send('upload' if rate == mbps else f'upload {rate}')
    start = time.monotonic()
    up = 0

    # The TCP receipt follows the payload on the same stream. Waiting for
    # it before draining the bounded queue blocks TCP and drops UDP data.
    async def count_upload():
        nonlocal up
        while True:
            item = await peer.data.get()
            if isinstance(item, bytes) and len(item) == 1000:
                up += 1

    receiver = asyncio.create_task(count_upload())
    try:
        total = number(await asyncio.wait_for(peer.messages.get(), seconds + 6), 'sent')
        up_duration = time.monotonic() - start
        await asyncio.sleep(.35)
    finally:
        receiver.cancel()
        await asyncio.gather(receiver, return_exceptions=True)
    changes = [abs(r - l) for l, r in zip(rtts, rtts[1:])]
    return dict(start_mbps=mbps, final_mbps=rate, samples=len(rtts), echo_loss_pct=loss(len(rtts), probes),
                median_ms=round(statistics.median(rtts), 1) if rtts else None,
                p95_ms=round(sorted(rtts)[math.ceil(.95 * len(rtts))-1], 1) if rtts else None,
                variation_ms=round(statistics.mean(changes), 1) if changes else None,
                down_mbps=round(down * .008 / duration, 2), down_loss_pct=loss(down, sent),
                up_mbps=round(up * .008 / up_duration, 2), up_loss_pct=loss(up, total))

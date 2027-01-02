"""Data-only ICE. Isolated from MacPilot's production relay and credentials."""
import asyncio
import ipaddress
import re
import socket
import subprocess
import sys

import ifaddr
from mac.mapping import discover, servers
from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription

from signaling.protocol import compact, eligible


def physical_addresses(interface=None):
    result = set()
    allowed = None
    if sys.platform == "darwin":
        ports = subprocess.check_output(
            ["/usr/sbin/networksetup", "-listallhardwareports"], text=True)
        allowed = set(re.findall(r'Hardware Port: [^\n]*(?:Wi-Fi|Ethernet)[^\n]*\nDevice: (en\d+)', ports))
    for adapter in ifaddr.get_adapters():
        if interface and adapter.name != interface:
            continue
        if allowed is not None and adapter.name not in allowed:
            continue
        pattern = r'en\d+' if sys.platform == 'darwin' else r'(en|eth|wl)\w+'
        if not re.fullmatch(pattern, adapter.name):
            continue
        for item in adapter.ips:
            addr = item.ip if isinstance(item.ip, str) else item.ip[0]
            if eligible(addr):
                result.add(addr)
    return result


class _ControlInbox(asyncio.Queue):
    """Make room for small ordered bursts within the old 32-frame byte budget."""

    def __init__(self):
        super().__init__(96)
        self.pending = 0

    def _put(self, message):
        super()._put(message)
        self.pending += len(message or b"")

    def _get(self):
        message = super()._get()
        self.pending -= len(message or b"")
        return message


class Peer:
    def __init__(self, stun, interface=None):
        if interface and (sys.platform != 'darwin' or not re.fullmatch('en[0-9]+', interface)):
            raise ValueError("expected a macOS hardware interface")
        self.hosts = physical_addresses(interface)
        if not self.hosts:
            raise ValueError('no physical address')
        urls = servers(stun)
        self.mapping = []
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.control = self.pc.createDataChannel("control", negotiated=True, id=0)
        self.probe = self.pc.createDataChannel("probe", negotiated=True, id=2,
                                                ordered=False, maxRetransmits=0)
        # A retransmission can unblock a burst of 10 ms mic frames, input and
        # heartbeats before the event loop can run the formal reader again.
        self.messages = _ControlInbox()
        self.data = asyncio.Queue(2048)
        self.formal = False

        def receive(msg, q):
            if q is self.messages:
                if not self.formal and q.qsize() >= 32:
                    return
                if self.control.readyState in ("closing", "closed"):
                    return
                if q.full() or (self.formal and q.pending + len(msg) > 32 * 12288):
                    # An ordered fragment cannot be discarded in isolation. Stop
                    # before dispatching any queued input from the failed path.
                    self.control.close()
                    while not q.empty():
                        q.get_nowait()
                    q.put_nowait(None)
                    return
            if not q.full():
                q.put_nowait(msg)

        for channel, q in [(self.control, self.messages), (self.probe, self.data)]:
            channel.on('message', lambda msg, q=q: receive(msg, q))

        # aiortc 1.18 does not expose per-interface gathering or SCTP-only
        # selected pairs via PeerConnection.getStats. Limit this instance only.
        self.ice = self.pc.sctp.transport.transport._connection
        gather = self.ice.get_component_candidates

        async def physical_only(component, addresses):
            allowed = [addr for addr in addresses if addr in self.hosts]
            candidates = await gather(component=component, addresses=allowed)
            # Scope only the lab sockets before any STUN/ICE sends. Darwin
            # IP_BOUND_IF / IPV6_BOUND_IF, from the system SDK headers.
            index = socket.if_nametoindex(interface) if interface else None
            jobs = []
            for protocol in self.ice._protocols:
                sock = protocol.transport.get_extra_info('socket')
                v4 = sock.family == socket.AF_INET
                level, opt = (socket.IPPROTO_IP, 25) if v4 else (socket.IPPROTO_IPV6, 125)
                if index:
                    sock.setsockopt(level, opt, index)
                    if sock.getsockopt(level, opt) != index:
                        raise ConnectionError('interface binding failed')
                if v4 and urls:
                    jobs.append(discover(protocol, urls))
            for observation, mapped in await asyncio.gather(*jobs):
                self.mapping.append(observation)
                candidates.extend(mapped)
            return candidates

        self.ice.get_component_candidates = physical_only

    async def describe(self, desc):
        await self.pc.setLocalDescription(desc)
        return compact(self.pc.localDescription.sdp, desc.type)

    async def offer(self):
        return await self.describe(await self.pc.createOffer())

    async def answer(self, offer):
        await self.pc.setRemoteDescription(RTCSessionDescription(compact(offer, "offer"), "offer"))
        return await self.describe(await self.pc.createAnswer())

    async def accept(self, answer):
        await self.pc.setRemoteDescription(RTCSessionDescription(compact(answer, "answer"), "answer"))

    def selected(self):
        pair = next((s for s in self.ice.get_statistics() if s.selected), None)
        if not pair:
            raise ConnectionError('no selected pair')
        a, b = pair.local_candidate, pair.remote_candidate
        if a.host not in self.hosts or any(
            c.transport.lower() != 'udp' or c.type not in ('host', 'srflx', 'prflx')
            or not eligible(c.host) for c in (a, b)
        ):
            raise ConnectionError('unexpected route')
        return dict(protocol='udp', local=a.type, remote=b.type,
                    family=ipaddress.ip_address(b.host).version,
                    public=ipaddress.ip_address(b.host).is_global)

    async def open(self):
        async with asyncio.timeout(18):
            while self.control.readyState != "open" or self.probe.readyState != "open":
                if self.pc.connectionState in ('failed', 'closed'):
                    raise ConnectionError('ICE/DTLS failed')
                await asyncio.sleep(.03)
        return self.selected()

    async def close(self):
        await self.pc.close()

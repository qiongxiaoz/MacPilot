"""Report observations for one IPv4 socket. No inference about inbound filtering."""
import asyncio
import ipaddress
import re
import socket

from aioice import stun
from aioice.candidate import Candidate, candidate_foundation, candidate_priority


def classify(observations):
    endpoints = dict(observations)
    if not endpoints:
        return "no-response"
    if len(endpoints) < 2:
        return "insufficient"
    return "same" if len(set(endpoints.values())) == 1 else "changed"


def servers(urls):
    urls = [urls] if isinstance(urls, str) and urls else urls or []
    if len(urls) > 4:
        raise ValueError("at most four STUN servers")
    for uri in urls:
        if not re.fullmatch(r'stun:[a-zA-Z0-9.-]+:[0-9]{1,5}', uri) or not 0 < int(uri.split(':')[2]) <= 65535:
            raise ValueError("invalid STUN URI")
    return list(dict.fromkeys(urls))


async def binding(protocol, uri):
    _, name, port = uri.split(':')
    try:
        async with asyncio.timeout(2.5):
            ip = await asyncio.to_thread(socket.gethostbyname, name)
            dest = (ip, int(port))
            req = stun.Message(stun.Method.BINDING, stun.Class.REQUEST)
            reply, sender = await protocol.request(req, dest, retransmissions=2)
            mapped = reply.attributes.get('XOR-MAPPED-ADDRESS')
            if (sender == dest and reply.message_method == stun.Method.BINDING and mapped
                    and ipaddress.ip_address(mapped[0]).version == 4 and mapped[1]):
                return dest, mapped
    except (OSError, stun.TransactionError, ValueError):
        pass
    return None


async def discover(protocol, urls):
    readings = await asyncio.gather(*(binding(protocol, uri) for uri in urls))
    observations = [value for value in readings if value is not None]
    local = protocol.local_candidate
    candidates = []
    for addr, port in dict.fromkeys(mapped for _, mapped in observations):
        candidates.append(Candidate(
            foundation=candidate_foundation("srflx", "udp", local.host),
            component=local.component, transport="udp", priority=candidate_priority(local.component, "srflx"),
            host=addr, port=port, type="srflx", related_address=local.host, related_port=local.port))
    return classify(observations), candidates

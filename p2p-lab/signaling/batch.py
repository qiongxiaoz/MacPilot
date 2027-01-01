"""One authenticated, bounded answer per test. No arbitrary messages or traffic."""
import hmac
import ipaddress
import json

from signaling.protocol import compact
from signaling.service import proof

NAT = ('disabled', 'no-response', 'insufficient', 'same', 'changed')
LAN = tuple(map(ipaddress.ip_network, ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')))


def category(host):
    ip = ipaddress.ip_address(host)
    if ip.is_global and not ip.is_multicast:
        return 'v6' if ip.version == 6 else 'v4'
    if any(ip in net for net in LAN):
        return 'lan'
    return None


def restrict(sdp, route):
    lines = []
    seen = set()
    for line in sdp.splitlines():
        if line.startswith('a=candidate:'):
            fields = line.split()
            endpoint = tuple(fields[4:6])
            if category(fields[4]) != route or endpoint in seen:
                continue
            seen.add(endpoint)
        lines.append(line)
    if not seen:
        raise ValueError("no candidates for route")
    return '\r\n'.join(lines) + '\r\n'


def pack(key, answers, nat, network):
    payload = json.dumps(dict(answers=answers, nat=nat, network=network))
    return json.dumps(dict(payload=payload, proof=proof(key, 'reply:'+payload)))


def parse(key, data, offered, *, allow_so=False):
    if len(data) > 49152:
        raise ValueError('oversized')
    doc = json.loads(data)
    if not isinstance(doc, dict) or doc.keys() != {'payload', 'proof'}:
        raise ValueError('unexpected envelope')
    payload = doc['payload']
    if (not isinstance(payload, str) or not isinstance(doc['proof'], str)
            or not hmac.compare_digest(doc['proof'].encode(), proof(key, 'reply:'+payload).encode())):
        raise PermissionError("unpaired")
    msg = json.loads(payload)
    fields = {'answers', 'nat', 'network'}
    if allow_so:
        fields.add('so')
    if not isinstance(msg, dict) or msg.keys() != fields:
        raise ValueError("unexpected fields")
    if allow_so:
        so = msg['so']
        if so not in ('mapping-failed', 'bind-failed', 'mapping-timeout'):
            if (not isinstance(so, dict) or so.keys() != {'host', 'port'}
                    or not isinstance(so['host'], str) or category(so['host']) != 'v4'
                    or type(so['port']) is not int or not 1024 <= so['port'] <= 65535):
                raise ValueError("invalid TCP candidate")
    answers = msg['answers']
    if (not isinstance(answers, dict) or msg['nat'] not in NAT
            or msg['network'] not in ('wifi', 'cellular')
            or not set(answers) <= set(offered) & {'lan', 'v4', 'v6'}
            or (msg['network'] != 'wifi' and 'lan' in answers)):
        raise ValueError("unexpected path")
    for route, sdp in answers.items():
        if not isinstance(sdp, str) or len(sdp) > 8192:
            raise ValueError("bad answer")
        try:
            if compact(sdp, 'answer') != sdp or restrict(sdp, route) != sdp:
                raise ValueError("bad candidate set")
        except IndexError as exc:
            raise ValueError("truncated candidate") from exc
    return msg

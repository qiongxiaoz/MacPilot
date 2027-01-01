"""Rebuild data-only SDP from a small allowlist; never forward arbitrary lines."""
import ipaddress
import re


def eligible(address):
    ip = ipaddress.ip_address(address)
    return not (ip.is_loopback or ip.is_multicast or ip.is_link_local or ip.is_unspecified
                or ip.is_reserved or '%' in address or (ip.version == 6 and ip.ipv4_mapped)
                or ip in ipaddress.ip_network('100.64.0.0/10')
                or ip in ipaddress.ip_network('fd7a:115c:a1e0::/48'))


def description(kind, user, password, fingerprint, candidates):
    if not (re.fullmatch(r'[a-zA-Z0-9+/]{4,64}', user)
            and re.fullmatch(r'[a-zA-Z0-9+/]{22,128}', password)
            and re.fullmatch(r'(?:[A-F0-9]{2}:){31}[A-F0-9]{2}', fingerprint)
            and 1 <= len(candidates) <= 24):
        raise ValueError('invalid ICE description')
    setup = 'actpass' if kind == 'offer' else 'active'
    lines = ['v=0', 'o=- 1 1 IN IP4 0.0.0.0', 's=-', 't=0 0', 'a=group:BUNDLE 0',
             'm=application 9 UDP/DTLS/SCTP webrtc-datachannel', 'c=IN IP4 0.0.0.0',
             'a=mid:0', 'a=sctp-port:5000', 'a=max-message-size:65536',
             'a=setup:' + setup, 'a=ice-ufrag:' + user, 'a=ice-pwd:' + password,
             'a=fingerprint:sha-256 ' + fingerprint]
    for c in candidates:
        match = re.fullmatch(r'[a-zA-Z0-9+/]{1,32} 1 udp (\d{1,10}) ([0-9A-Fa-f:.]+) (\d{1,5}) typ (host|srflx)', c, re.ASCII)
        if not match or not (0 < int(match[1]) < 2**31 and eligible(match[2])
                             and 0 < int(match[3]) <= 65535):
            raise ValueError('invalid direct candidate')
        lines.append("a=candidate:" + c)
    return '\r\n'.join(lines + ['a=end-of-candidates', ''])


def compact(sdp, kind):
    def field(prefix):
        for line in sdp.splitlines():
            if line.startswith(prefix):
                return line[len(prefix):]
        raise ValueError('missing field')
    candidates = []
    for line in sdp.splitlines():
        if line.startswith('a=candidate:'):
            fields = line[12:].split()
            if fields[2].lower() != 'udp' or fields[7] not in ('host', 'srflx'):
                raise ValueError('unsupported route')
            fields[2] = 'udp'
            candidates.append(' '.join(fields[:8]))
    return description(kind, field('a=ice-ufrag:'), field('a=ice-pwd:'),
                       field('a=fingerprint:sha-256 '), candidates)

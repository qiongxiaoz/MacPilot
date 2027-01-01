"""HTTPS or USB bootstraps one authenticated offer/answer; traffic only on direct paths."""
import argparse
import asyncio
import contextlib
import ipaddress
import re
from contextlib import AsyncExitStack
import json
import logging
import secrets
import subprocess
import time

from aiortc.exceptions import InvalidStateError
from mac.direct import Peer, physical_addresses
from mac.mapping import servers
from mac.routes import ORDER, TCP_ROUTES, race, sample
from mac.tcp import Listener, public_host
from mac.simultaneous import TcpMapping, Simultaneous
from signaling.batch import parse, restrict, category
from mac.measure import measure
from signaling.service import proof

PACKAGE = "io.github.qiongxiaoz.macpilot.p2plab"
PRIVATE = ("shell", "-T", "run-as", PACKAGE)
DEFAULTS = ["stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478"]


def adb(*args, data=None):
    return subprocess.run(["adb", "-d", *args], input=data, capture_output=True,
                          check=True, timeout=10).stdout


def public_families(sdp):
    addresses = [ipaddress.ip_address(line.split()[4]) for line in sdp.splitlines()
                 if line.startswith('a=candidate:')]
    return {ip.version for ip in addresses if ip.is_global}


def summary(sdp):
    lines = [line.split() for line in sdp.splitlines() if line.startswith('a=candidate:')]
    return dict(public=sorted(public_families(sdp)), host=sum(row[7] == "host" for row in lines),
                mapped=sum(row[7] == "srflx" for row in lines),
                global_v6=sum(":" in row[4] and ipaddress.ip_address(row[4]).is_global
                              for row in lines))


async def signal(offers, args, tcp, mapping, tcp_status, so, so_status):
    # Batch keys only travel inside the paired envelope or trusted USB channel.
    if not args.live:
        adb("shell", "am", "force-stop", PACKAGE)
    key = secrets.token_bytes(32)
    payload = json.dumps(dict(offers=offers, servers=args.stun, tcp=tcp, tcpStatus=tcp_status,
                              so=so, soStatus=so_status, mapping=mapping,
                              seconds=args.seconds, mbps=args.mbps, live=args.live_id))
    config = json.dumps(dict(key=key.hex(), payload=payload,
                             proof=proof(key, "batch:"+payload))).encode()
    if args.online:
        data = await args.online.exchange(args.live_id, config)
        reply = parse(key, data, offers, allow_so=bool(so))
        args.online.confirm()
        return reply
    private = PRIVATE
    clear = (*private, "rm", "-f", "lab-session", "lab-answer", "lab-writing", "lab-temp")
    adb(*clear)
    try:
        adb(*private, "tee", "lab-temp", data=config)
        adb(*private, "mv", "lab-temp", "lab-session")
        if not args.live:
            adb("shell", "am", "start", "-n", PACKAGE + "/lab.macpilot.Lab")
        async with asyncio.timeout(24):
            while True:
                try:
                    data = await asyncio.to_thread(adb, *private, "head", "-c", "49153", "lab-answer")
                except subprocess.CalledProcessError:
                    await asyncio.sleep(.075 if so else .4)
                    continue
                return parse(key, data, offers, allow_so=bool(so))
    finally:
        adb(*clear)
        print("USB signaling closed", flush=True)


def shared_wifi(hosts, *, routed=False):
    # No LAN listener on cellular, even if --tcp is left in the command.
    info = adb("shell", "ip", "-4", "addr", "show", "wlan0").decode()
    for cidr in re.findall(r"inet ([0-9./]+)", info):
        phone = ipaddress.ip_interface(cidr)
        if category(str(phone.ip)) != 'lan':
            continue
        for host in sorted(hosts):
            if category(host) != 'lan' or ipaddress.ip_address(host) == phone.ip:
                continue
            if ipaddress.ip_address(host) in phone.network:
                return host
            if routed:
                # One WLAN may place two clients on separate routed subnets.
                # Only check this Mac's selected physical address, never a range.
                try:
                    reply = adb('shell', 'ping', '-I', 'wlan0', '-c', '2', '-W', '1', host)
                except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                    continue
                if f'bytes from {host}:'.encode() in reply:
                    return host
    return None


async def attempt(args):
    report = getattr(args, "report", print)
    start = time.monotonic()
    peers, offers = {}, {}
    hosts = physical_addresses(args.interface)
    if not hosts:
        raise ConnectionError("no physical address")
    if args.online:
        # Only advertise private UDP candidates to an authenticated Wi-Fi peer.
        # The ICE probe still has to prove local reachability.
        wifi = args.network == "wifi" and any(category(h) == "lan" for h in hosts)
    else:
        wifi = shared_wifi(hosts, routed=args.routed_wifi)
    if args.routed_wifi and not wifi:
        raise ConnectionError("no reachable Wi-Fi peer")
    async with AsyncExitStack() as stack:
        async def prepare(route):
            peer = Peer(args.stun if route == 'v4' else [], args.interface)
            stack.push_async_callback(peer.close)
            peers[route] = peer
            peer.hosts = {ip for ip in hosts if ipaddress.ip_address(ip).version ==
                          (6 if route == 'v6' else 4)}
            try:
                offers[route] = restrict(await peer.offer(), route)
            except (ValueError, OSError):
                report("unavailable", route, "no usable local candidate")

        so_status = 'off'

        async def prepare_so():
            nonlocal so_status
            local = next((h for h in sorted(hosts) if ':' not in h), None)
            if not local:
                so_status = 'no-ipv4'
                return
            try:
                so_status = 'bind-failed'
                source = await stack.enter_async_context(TcpMapping(local, args.interface))
                so_status = 'mapping-failed'
                endpoint = await source.discover()
                so_status = 'reuse-failed'
                peers['tcp-so'] = await stack.enter_async_context(Simultaneous(source, endpoint))
                so_status = 'mapped'
            except TimeoutError:
                so_status = 'mapping-timeout'
            except (OSError, ValueError):
                pass  # Independent UDP and passive TCP probes can still succeed.

        work = []
        if args.tcp_so:
            work.append(prepare_so())
        if wifi:
            work.append(prepare('lan'))
        if not args.routed_wifi and any(category(addr) == 'v6' for addr in hosts):
            work.append(prepare('v6'))
        if args.stun and any(':' not in addr for addr in hosts):
            work.append(prepare('v4'))
        await asyncio.gather(*work)
        tcp = None
        tcp_route = 'public-tcp' if args.public_tcp else 'tcp'
        tcp_status = 'off'
        host = None
        if args.public_tcp:
            host = public_host(hosts)
            tcp_status = 'no-public-address'
        elif args.tcp:
            host = wifi
            tcp_status = 'no-shared-wifi'
        if host:
            try:
                listener = Listener(host, public=args.public_tcp)
                peers[tcp_route] = await stack.enter_async_context(listener)
                tcp = listener.settings
                tcp_status = 'ready'
            except OSError:
                tcp_status = 'bind-failed'
        mapping = peers['v4'].mapping if 'v4' in peers else []
        report('Mac NAT', mapping, 'offers', sorted(offers), tcp_route, tcp_status, flush=True)
        so = peers.get('tcp-so')
        if args.tcp_so:
            report('Mac TCP SO', so_status, flush=True)
        reply = await signal(offers, args, tcp, mapping, tcp_status, so.settings if so else None, so_status)
        report("Android", reply['network'], 'NAT', reply['nat'], 'answers',
              sorted(reply['answers']), flush=True)
        routes = list(reply['answers'])
        if so:
            if isinstance(reply['so'], dict):
                routes.append('tcp-so')
                report('Android TCP SO mapped', flush=True)
            else:
                so_status = 'Android ' + reply['so']
        if tcp and (args.public_tcp or reply['network'] == 'wifi'):
            routes.append(tcp_route)
        for route in ORDER:
            if route not in routes:
                reason = 'no eligible endpoint'
                if route == 'tcp-so':
                    reason = so_status
                elif route in TCP_ROUTES:
                    reason = tcp_status if route == tcp_route else 'disabled'
                report('skip', route, reason)

        async def probe(route):
            peer = peers[route]
            try:
                if route == 'tcp-so':
                    await peer.connect((reply['so']['host'], reply['so']['port']))
                elif route not in TCP_ROUTES:
                    await peer.accept(reply['answers'][route])
                await peer.open()
                path = peer.selected()
                if route not in TCP_ROUTES and (path['public'] != (route != 'lan') or
                                       path['family'] != (6 if route == 'v6' else 4)):
                    raise ConnectionError("unexpected route")
                network = await asyncio.wait_for(peer.messages.get(), 3)
                if network != reply['network']:
                    raise ConnectionError('network changed')
                q = await sample(peer)
                report("probe", route, round(q.median, 1), "ms", "loss", q.loss, flush=True)
                return q
            except (InvalidStateError, OSError, ValueError, asyncio.CancelledError) as exc:
                report("probe stopped", route, getattr(peer, 'phase', ''), type(exc).__name__, flush=True)
                if route not in TCP_ROUTES:
                    stats = peer.ice.get_statistics()
                    report('ICE responses', sum(s.responses_received for s in stats),
                          'incoming', sum(s.requests_received for s in stats))
                if isinstance(exc, asyncio.CancelledError):
                    raise
                return None

        async def deliver(route, quality):
            peer = peers[route]
            if getattr(args, "direct_session", None):
                peer.formal = True
                return await args.direct_session(peer, route, quality)
            if args.live:
                from mac.live import Live
                report("Live selected", route, "setup_s", round(time.monotonic()-start, 2), flush=True)
                await Live(peer, quality).run()
                return
            try:
                async with asyncio.timeout(2 * args.seconds + 14):
                    path = peer.selected()
                    if args.simulate_udp_loss and route not in TCP_ROUTES:
                        report("SIMULATED: dropping verified UDP path", route, flush=True)
                        raise ConnectionError("simulated UDP failure")
                    rate = quality.rate(args.mbps)
                    report("Selected", route, path, "setup_s", round(time.monotonic()-start, 2),
                          "load", rate, "Mbps", flush=True)
                    peer.control.send(f'start {rate}')
                    report = await measure(peer, args.seconds, rate)
                    if peer.selected() != path or not all(report[k] for k in
                                                            ('samples','down_mbps','up_mbps')):
                        raise ConnectionError("no delivery")
                    report.update(path, route=route, network=reply['network'], target_mbps=args.mbps)
                    peer.control.send(json.dumps(report))
                    if await asyncio.wait_for(peer.messages.get(), 4) != 'received':
                        raise ConnectionError('no receipt')
                    report("DELIVERED", json.dumps(report), flush=True)
            except (InvalidStateError, OSError, ValueError) as exc:
                report("delivery failed", route, type(exc).__name__, flush=True)
                if route not in TCP_ROUTES:
                    await peer.close()
                raise ConnectionError("try standby") from exc

        try:
            await race(routes, probe, deliver)
        except ConnectionError:
            report("No verified direct path. Relay disabled. Retry with a new round.")
            raise


async def desktop(args):
    from mac.live import EndSession, sessions
    args.live_id = secrets.token_hex(20)
    adb("shell", "am", "force-stop", PACKAGE)
    cleanup = (*PRIVATE, "rm", "-f", "lab-invite", "lab-ready", "lab-session", "lab-temp", "lab-writing", "lab-answer")
    adb(*cleanup)
    first = True

    async def negotiate():
        nonlocal first
        deadline = time.monotonic() + (180 if first else 25)
        while time.monotonic() < deadline:
            try:
                token = (await asyncio.to_thread(adb, *PRIVATE, "head", "-c", "64", "lab-ready")).strip()
                if token == b'stop':
                    raise EndSession()
                if token == args.live_id.encode():
                    break
            except subprocess.CalledProcessError:
                pass
            await asyncio.sleep(.4)
        else:
            print("Phone did not request a session in time", flush=True)
            raise EndSession()
        first = False
        adb(*PRIVATE, 'rm', '-f', 'lab-ready')
        await attempt(args)

    try:
        adb(*PRIVATE, "tee", "lab-invite", data=args.live_id.encode())
        adb("shell", "am", "start", "-n", PACKAGE + "/lab.macpilot.Lab", "--ez", "desktop", "true")
        print("Waiting for Connect on phone", flush=True)
        await sessions(negotiate)
        return 0
    except (OSError, subprocess.SubprocessError) as ex:
        print("Live session unavailable", type(ex).__name__, flush=True)
        return 1
    finally:
        with contextlib.suppress(subprocess.SubprocessError):
            adb(*cleanup)


async def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("--signal", help="HTTPS origin of the standalone Lab rendezvous")
    cli.add_argument("--device", help="private phone record for --signal (default: Lab Application Support)")
    cli.add_argument("--credentials", help="private token file for --signal")
    cli.add_argument("--live", action="store_true", help="foreground desktop after phone confirmation")
    cli.add_argument("--seconds", type=int, choices=range(1, 16), default=4)
    cli.add_argument("--mbps", type=int, choices=range(1, 17), default=4)
    cli.add_argument("--rounds", type=int, choices=range(1, 21), default=1)
    cli.add_argument("--stun", action="append", help="repeat for multiple STUN nodes, empty for LAN")
    tcp_mode = cli.add_mutually_exclusive_group()
    tcp_mode.add_argument("--tcp", action="store_true", help="allow a temporary same-Wi-Fi TLS listener")
    tcp_mode.add_argument("--public-tcp", action="store_true",
                          help="allow temporary TLS on a global address assigned to the Wi-Fi interface")
    cli.add_argument("--tcp-so", action="store_true",
                     help="use Stuntman TCP STUN and paired IPv4 simultaneous open (no listener)")
    cli.add_argument("--simulate-udp-loss", action="store_true",
                     help="simulate UDP failure after probing (LAN fallback test only)")
    cli.add_argument("--routed-wifi", action="store_true",
                     help="allow reachable clients on different subnets of the same Wi-Fi")
    cli.add_argument("--interface", help="scope only the probe sockets to this Mac hardware interface")
    args = cli.parse_args()
    args.live_id = ""
    args.online = None
    if bool(args.signal) != bool(args.credentials) or (args.device and not args.signal):
        cli.error("use --signal and --credentials together")
    if args.signal and (not args.live or args.tcp or args.public_tcp or args.routed_wifi):
        cli.error("online mode needs --live and uses no TCP listener or USB LAN checks")
    if args.live and (args.rounds != 1 or args.simulate_udp_loss):
        cli.error("live sessions manage their own reconnects")
    args.stun = servers([] if args.stun == [""] else args.stun or DEFAULTS)
    if args.routed_wifi and (args.stun or args.public_tcp or args.tcp_so):
        cli.error("use --routed-wifi only for LAN with --stun ''")
    if (args.public_tcp or args.tcp_so) and not args.stun:
        cli.error("public TCP cannot be used with the LAN-only --stun '' option")
    if args.routed_wifi or args.public_tcp or args.tcp_so:
        ports = subprocess.check_output(["/usr/sbin/networksetup", "-listallhardwareports"], text=True)
        if args.interface not in re.findall(r"Hardware Port: Wi-Fi\nDevice: (en\d+)", ports):
            cli.error("specify a physical Wi-Fi interface with --interface")
    if args.simulate_udp_loss and (not args.tcp or args.stun):
        cli.error("use --simulate-udp-loss only with --tcp --stun ''")
    logging.disable(logging.CRITICAL)
    if args.signal:
        from mac.online import online_desktop
        return await online_desktop(args, attempt)
    if args.live:
        return await desktop(args)
    wins = 0
    for i in range(args.rounds):
        print("Round", i+1, "/", args.rounds, flush=True)
        try:
            await attempt(args)
            wins += 1
        except (subprocess.SubprocessError, FileNotFoundError) as ex:
            print("USB command",type(ex).__name__, getattr(ex, "returncode", None))
            print("Check USB authorization, adb and debug APK.")
            break
        except (OSError, ValueError) as exc:
            print("FAILED", type(exc).__name__, "check device and ICE status", flush=True)
    print(f"Completed {wins}/{args.rounds}")
    return 0 if wins == args.rounds else 1


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))

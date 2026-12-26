"""One list/get/put operation per authenticated socket, rooted at ~/MacPilot Share."""
import asyncio
from contextlib import contextmanager
import json
import os
from pathlib import Path
import secrets
import stat

from aiohttp import WSMsgType

MAX_SIZE = 50 * 1024 * 1024
CHUNK = 64 * 1024
PAGE = 100
DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW


class Refused(Exception):
    pass


def valid(name):
    return (isinstance(name, str) and name and not name.startswith(".")
            and not any(c in name for c in "/\\:") and name.isprintable()
            and len(name.encode("utf-8")) <= 255)


@contextmanager
def folder(path):
    """Never resolve a client component relative to the process working directory."""
    if not isinstance(path, list) or len(path) > 32 or not all(map(valid, path)):
        raise Refused("path")
    root = Path.home() / "MacPilot Share"
    root.mkdir(mode=0o700, exist_ok=True)
    fd = os.open(root, DIR)
    try:
        for component in path:
            child = os.open(component, DIR, dir_fd=fd)
            os.close(fd)
            fd = child
        yield fd
    finally:
        os.close(fd)


def listing(fd, offset):
    if type(offset) is not int or offset < 0:
        raise Refused("path")
    entries = []
    with os.scandir(fd) as iterator:
        for item in iterator:
            if not valid(item.name):
                continue
            try:
                info = item.stat(follow_symlinks=False)
            except FileNotFoundError:
                continue
            directory = stat.S_ISDIR(info.st_mode)
            if directory or (stat.S_ISREG(info.st_mode) and info.st_nlink == 1):
                entries.append(dict(name=item.name, directory=directory, size=info.st_size))
    entries.sort(key=lambda item: (not item["directory"], item["name"].casefold(), item["name"]))
    return dict(type="list", entries=entries[offset:offset+PAGE], more=len(entries)>offset+PAGE)


def check(host, pub):
    if host.done.is_set() or not host.auth.devices.known(pub):
        raise Refused("revoked")
    if not host.files_enabled:
        raise Refused("disabled")
    if host.check_lock(force=True):
        raise Refused("locked")
    if host.device and host.device != pub:
        raise Refused("busy")


async def receive(host, pub, ws):
    msg = await ws.receive(timeout=20)
    check(host, pub)
    if msg.type == WSMsgType.BINARY:
        return msg.data
    if msg.type == WSMsgType.TEXT and len(msg.data) <= 16384:
        data = json.loads(msg.data)
        if isinstance(data, dict):
            return data
    raise Refused("protocol")


async def download(host, pub, ws, fd, name):
    # O_NONBLOCK also prevents a swapped-in FIFO from stalling the host.
    raw = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd)
    try:
        info = os.fstat(raw)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise Refused("path")
        if info.st_size > MAX_SIZE:
            raise Refused("size")
        await ws.send_json(dict(type="get", size=info.st_size))
        total = 0
        while total < info.st_size:
            check(host, pub)
            block = os.read(raw, min(CHUNK, info.st_size-total))
            if not block:
                raise Refused("changed")
            await ws.send_bytes(block)
            total += len(block)
            if await receive(host, pub, ws) != {"ack": total}:
                raise Refused("protocol")
        check(host, pub)
        if os.fstat(raw).st_mtime_ns != info.st_mtime_ns:
            raise Refused("changed")
        await ws.send_json(dict(type="done", size=total))
    finally:
        os.close(raw)


async def upload(host, pub, ws, fd, name, size):
    if type(size) is not int or not -1 <= size <= MAX_SIZE:
        raise Refused("size")
    try:
        os.stat(name, dir_fd=fd, follow_symlinks=False)
    except FileNotFoundError:
        pass
    else:
        raise FileExistsError()
    temp = ".incoming-" + secrets.token_hex(16)
    raw = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=fd)
    try:
        with os.fdopen(raw, "wb") as target:
            total = 0
            while True:
                await ws.send_json(dict(type="put", ack=total))
                data = await receive(host, pub, ws)
                if isinstance(data, dict):
                    if data != {"finish": total} or (size >= 0 and size != total):
                        raise Refused("changed")
                    break
                if not 0 < len(data) <= CHUNK or total+len(data) > MAX_SIZE:
                    raise Refused("size")
                target.write(data)
                total += len(data)
        check(host, pub)
        # Publish only after complete receipt; link fails if a destination now exists.
        os.link(temp, name, src_dir_fd=fd, dst_dir_fd=fd, follow_symlinks=False)
    finally:
        os.unlink(temp, dir_fd=fd)
    await ws.send_json(dict(type="done", size=total))


async def transfer(host, ws, pub):
    await ws.send_json(dict(type="ready"))
    request = await receive(host, pub, ws)
    if not isinstance(request, dict):
        raise Refused("protocol")
    action, name = request.get("op"), request.get("name")
    with folder(request.get("path")) as fd:
        if action == "list":
            result = listing(fd, request.get("offset", 0))
            check(host, pub)
            await ws.send_json(result, dumps=lambda obj: json.dumps(obj, ensure_ascii=False))
        elif not valid(name):
            raise Refused("path")
        elif action == "get":
            await download(host, pub, ws, fd, name)
        elif action == "put":
            await upload(host, pub, ws, fd, name, request.get("size"))
        else:
            raise Refused("protocol")


async def serve(host, ws, pub, method):
    if method != "resume" or not host.auth.devices.known(pub):
        await ws.close(code=1008)
        return ws
    error = None
    try:
        check(host, pub)
        if getattr(host, "files_device", None) is not None:
            raise Refused("busy")
        host.files_device = pub
        try:
            # Each block already has a 20 s acknowledgement timeout.
            async with asyncio.timeout(1800):
                await transfer(host, ws, pub)
        finally:
            host.files_device = None
    except Refused as exc:
        error = str(exc)
    except FileExistsError:
        error = "exists"
    except (OSError, ValueError, RecursionError):
        error = "io"
    try:
        if error and not ws.closed:
            await ws.send_json(dict(type="error", error=error))
    except ConnectionError:
        pass
    finally:
        await ws.close()
    return ws
